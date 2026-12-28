package dev.insight.agent

import dev.insight.llm.LlmTool
import dev.insight.prompts.PromptTool
import dev.insight.prompts.PromptToolPolicy

/**
 * Declares this tool in a [dev.insight.prompts.PromptPipeline]. [required] tools are the ones the workflow cannot
 * function without. search_tools follows from the registry and cannot be declared.
 */
fun LlmTool.asPromptTool(required: Boolean = false): PromptTool {
    require(name != SEARCH_TOOLS) { "'$SEARCH_TOOLS' is managed by ToolSet" }
    return PromptTool(name, description, required)
}

/** Declares these tools, in this order; those named in [required] cannot be disabled. */
fun List<LlmTool>.asPromptTools(required: Set<String> = emptySet()): List<PromptTool> {
    val unknown = required - map { it.name }.toSet()
    require(unknown.isEmpty()) { "Required tools are not among the tools: $unknown" }
    return map { it.asPromptTool(it.name in required) }
}

/**
 * [tools] as the user configured them: without the disabled ones, and with edited descriptions. Order is kept, and tools
 * the pipeline does not declare pass through. Apply it last, when handing the tools to a backend or runner, to both the
 * tool list and the registry: a tool disabled only in the list could still be loaded with search_tools.
 */
fun PromptToolPolicy.applyTo(tools: List<ChatTool>): List<ChatTool> = if (isDefault) tools else tools.mapNotNull(::applyTo)

/** [registry] as the user configured it, with the tools left under their original topics. */
fun PromptToolPolicy.applyTo(registry: ToolRegistry): ToolRegistry = if (isDefault) registry else registry.mapTools(::applyTo)

private fun PromptToolPolicy.applyTo(tool: ChatTool): ChatTool? {
    val name = tool.definition.name
    if (!isEnabled(name)) return null
    return descriptions[name]?.let { DescribedTool(tool, it) } ?: tool
}
