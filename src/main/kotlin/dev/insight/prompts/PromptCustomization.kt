package dev.insight.prompts

/** A text that replaces a default, with the fingerprint of the default it was written against. */
data class PromptOverride(
    val text: String,
    val defaultFingerprint: String,
) {
    /** Whether [default], the bundled text of today, differs from the one this override was based on. */
    fun defaultChanged(default: String): Boolean = defaultFingerprint != promptHash(default)

    companion object {
        fun of(
            text: String,
            default: String,
        ) = PromptOverride(text, promptHash(default))
    }
}

/** What a user changed about the tools of one pipeline, by tool name. */
data class PromptToolOverrides(
    val disabled: Set<String> = emptySet(),
    val descriptions: Map<String, PromptOverride> = emptyMap(),
) {
    val isEmpty: Boolean get() = disabled.isEmpty() && descriptions.isEmpty()
}

/**
 * All of a user's prompt edits, as an immutable value: each `with…` function returns a changed copy. A text equal to its
 * default is not stored. Entries whose part or pipeline is unknown are kept, since an optional feature may be off.
 *
 * Texts are stored as given; check them with [PromptPart.validate] or [PromptTool.validate] before saving. [Prompts]
 * ignores invalid ones.
 */
class PromptCustomization(
    parts: Map<String, PromptOverride> = emptyMap(),
    tools: Map<String, PromptToolOverrides> = emptyMap(),
) {
    /** Edited texts by [PromptPart.id]. */
    val parts: Map<String, PromptOverride> = parts.toMap()

    /** Tool changes by [PromptPipeline.id]. */
    val tools: Map<String, PromptToolOverrides> =
        tools.filterValues { !it.isEmpty }.mapValues { (_, value) ->
            PromptToolOverrides(value.disabled.toSet(), value.descriptions.toMap())
        }

    val isEmpty: Boolean get() = parts.isEmpty() && tools.isEmpty()

    /** Why the stored text of [part] is not in use; empty when it is, or when there is none. */
    fun problems(part: PromptPart): List<PromptProblem> = parts[part.id]?.let { part.validate(it.text) }.orEmpty()

    /** Whether the default of [part] changed since the user edited it. */
    fun defaultChanged(part: PromptPart): Boolean = parts[part.id]?.defaultChanged(part.default) == true

    fun withText(
        part: PromptPart,
        text: String,
    ): PromptCustomization = PromptCustomization(parts.withOverride(part.id, text, part.default), tools)

    /** Resets the part to its default, in every pipeline that uses it. */
    fun withoutText(partId: String): PromptCustomization = PromptCustomization(parts - partId, tools)

    fun withToolEnabled(
        pipeline: PromptPipeline,
        tool: PromptTool,
        enabled: Boolean,
    ): PromptCustomization {
        require(enabled || !tool.required) { "Tool '${tool.name}' of '${pipeline.id}' is required" }
        return withTools(pipeline) { it.copy(disabled = if (enabled) it.disabled - tool.name else it.disabled + tool.name) }
    }

    fun withToolDescription(
        pipeline: PromptPipeline,
        tool: PromptTool,
        description: String,
    ): PromptCustomization =
        withTools(pipeline) { it.copy(descriptions = it.descriptions.withOverride(tool.name, description, tool.description)) }

    /** Resets the tools of a pipeline to their defaults. */
    fun withoutTools(pipelineId: String): PromptCustomization = PromptCustomization(parts, tools - pipelineId)

    private fun withTools(
        pipeline: PromptPipeline,
        change: (PromptToolOverrides) -> PromptToolOverrides,
    ) = PromptCustomization(parts, tools + (pipeline.id to change(tools[pipeline.id] ?: PromptToolOverrides())))

    /** Saving an unchanged text again keeps what it was based on, so that a changed default stays noticeable. */
    private fun Map<String, PromptOverride>.withOverride(
        key: String,
        text: String,
        default: String,
    ): Map<String, PromptOverride> =
        when (text) {
            default -> this - key
            this[key]?.text -> this
            else -> this + (key to PromptOverride.of(text, default))
        }

    override fun equals(other: Any?): Boolean = other is PromptCustomization && parts == other.parts && tools == other.tools

    override fun hashCode(): Int = 31 * parts.hashCode() + tools.hashCode()

    companion object {
        val EMPTY = PromptCustomization()
    }
}
