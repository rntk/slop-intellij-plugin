package dev.insight.callgraph

import dev.insight.agent.asPromptTools
import dev.insight.llm.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable

/** Explanations of the code between the symbols of a source. */
internal object SchematicGapPrompts {
    private const val ID = "callgraph.gap-summary"

    val SYSTEM = PromptPart("$ID.system", "Instructions", PromptRole.SYSTEM, "schematic-gap-system.md")
    val INPUT =
        PromptPart(
            "$ID.input",
            "Code to explain",
            PromptRole.USER,
            "evidence-input.md",
            listOf(PromptVariable("input", "The lines to explain, facts from the IDE and the surrounding code.")),
        )

    val PIPELINE =
        PromptPipeline(
            ID,
            "Gap explanations",
            PromptGroups.CANVAS,
            "Explains the code between the functions and classes of a source.",
            PromptApi.LLM,
            listOf(SYSTEM, INPUT),
            gapTools(GapSource("", emptyList(), "")).map { it.definition }.asPromptTools(),
        ) { prompts ->
            val source = GapSource("src/Config.kt", listOf("package app", "val retries = 3", "fun load() = retries"), "Kotlin file")
            gapMessages(prompts, source, GapUnit(1, 1)).toPromptPreview()
        }
}

internal class CallGraphPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> = listOf(SchematicGapPrompts.PIPELINE)
}
