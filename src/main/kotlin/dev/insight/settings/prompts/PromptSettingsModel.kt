package dev.insight.settings.prompts

import dev.insight.prompts.PromptCatalog
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptOverride
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptProblem
import dev.insight.prompts.PromptTool
import dev.insight.prompts.PromptToolOverrides
import dev.insight.prompts.Prompts

/** Something with an editable text on the prompt settings page. Equal fields share one draft. */
internal sealed interface PromptField {
    val title: String

    /** The bundled text of today. */
    val default: String

    fun validate(text: String): List<PromptProblem>
}

/** A part has one text for all the pipelines that list it, so the field does not name a pipeline. */
internal data class PartField(
    val part: PromptPart,
) : PromptField {
    override val title get() = part.title
    override val default get() = part.default

    override fun validate(text: String) = part.validate(text)
}

/** A tool of one pipeline; its text is the description. */
internal data class ToolField(
    val pipeline: PromptPipeline,
    val tool: PromptTool,
) : PromptField {
    override val title get() = tool.name
    override val default get() = tool.description

    override fun validate(text: String) = tool.validate(text)
}

/** Why an edit cannot be saved. */
internal data class InvalidPromptEdit(
    val pipeline: PromptPipeline,
    val field: PromptField,
    val problems: List<PromptProblem>,
)

/**
 * The state and rules of the prompt settings page: an unsaved draft of the customization, on top of the one that was
 * stored when the page was opened. Not thread-safe, but [draft] is an immutable value that any thread may read.
 */
internal class PromptSettingsModel(
    val catalog: PromptCatalog,
    stored: PromptCustomization,
) {
    private var original = stored

    /** The edits as they would be saved, invalid texts included; [Prompts] uses the default for those. */
    var draft = stored
        private set

    /** Fields whose changed default the user has seen and rejected. */
    private val acceptedDefaults = HashSet<PromptField>()

    val isModified: Boolean get() = draft != original

    /** Discards the draft in favor of [stored]. */
    fun load(stored: PromptCustomization) {
        original = stored
        draft = stored
        acceptedDefaults.clear()
    }

    fun fields(pipeline: PromptPipeline): List<PromptField> =
        pipeline.parts.map(::PartField) + pipeline.tools.map { ToolField(pipeline, it) }

    /** The text to edit: the customized one, even when it is invalid, or else the default. */
    fun text(field: PromptField): String = draft.override(field)?.text?.withPlainLineEndings() ?: field.default

    /** Returning to the stored text or to the default leaves no trace of the edit. */
    fun setText(
        field: PromptField,
        text: String,
    ) {
        if (text == text(field)) return
        val stored = original.override(field)?.takeIf { it.text.withPlainLineEndings() == text && field !in acceptedDefaults }
        draft = draft.withOverride(field, stored ?: if (text == field.default) null else PromptOverride.of(text, field.default))
    }

    /** Why the text of [field] cannot be used; empty for a default. */
    fun problems(field: PromptField): List<PromptProblem> = draft.override(field)?.let { field.validate(it.text) }.orEmpty()

    /** Whether the text is as it was stored, as opposed to edited on this page. */
    fun isStoredText(field: PromptField): Boolean = draft.override(field) == original.override(field)

    fun isTextCustomized(field: PromptField): Boolean = draft.override(field) != null && text(field) != field.default

    fun isCustomized(field: PromptField): Boolean = isTextCustomized(field) || field is ToolField && !isEnabled(field)

    fun isCustomized(pipeline: PromptPipeline): Boolean = fields(pipeline).any(::isCustomized)

    val isAnyCustomized: Boolean get() = catalog.pipelines.any(::isCustomized)

    fun hasProblems(pipeline: PromptPipeline): Boolean = fields(pipeline).any { problems(it).isNotEmpty() }

    /**
     * Whether the default changed after the stored text was written. Editing the text does not settle that, so it holds
     * until the user resets the field, calls [acceptDefault], or saves an edit.
     */
    fun defaultChanged(field: PromptField): Boolean =
        isTextCustomized(field) && field !in acceptedDefaults && original.override(field)?.defaultChanged(field.default) == true

    fun defaultChanged(pipeline: PromptPipeline): Boolean = fields(pipeline).any(::defaultChanged)

    /** Keeps the user's text although the default changed. */
    fun acceptDefault(field: PromptField) {
        val override = draft.override(field) ?: return
        acceptedDefaults += field
        draft = draft.withOverride(field, PromptOverride.of(override.text, field.default))
    }

    /** A required tool is always on, even if it was disabled before it became required. */
    fun isEnabled(field: ToolField): Boolean = field.tool.required || field.tool.name !in draft.tools[field.pipeline.id]?.disabled.orEmpty()

    fun setEnabled(
        field: ToolField,
        enabled: Boolean,
    ) {
        draft = draft.withToolEnabled(field.pipeline, field.tool, enabled)
    }

    /** Back to the default text; also turns a tool on again. */
    fun reset(field: PromptField) {
        draft = draft.withOverride(field, null)
        if (field is ToolField) setEnabled(field, true)
    }

    /** Resets the texts and tools of [pipeline], shared parts included; see [sharedCustomizedParts]. */
    fun reset(pipeline: PromptPipeline) {
        draft = pipeline.parts.fold(draft.withoutTools(pipeline.id)) { edits, part -> edits.withoutText(part.id) }
    }

    /** Resets all known pipelines. Edits of features that are not available now are kept. */
    fun resetAll() = catalog.pipelines.forEach(::reset)

    /** The pipelines other than [pipeline] that an edit of [part] affects. */
    fun otherUsers(
        part: PromptPart,
        pipeline: PromptPipeline,
    ): List<PromptPipeline> = catalog.pipelinesUsing(part.id).filter { it.id != pipeline.id }

    /** The edited parts that resetting [pipeline] would reset for other pipelines too. */
    fun sharedCustomizedParts(pipeline: PromptPipeline): List<PromptPart> =
        pipeline.parts.filter { isCustomized(PartField(it)) && otherUsers(it, pipeline).isNotEmpty() }

    /**
     * The first edit that must not be saved. A stored text that has become invalid does not count until it is edited, so
     * that it cannot block saving other edits.
     */
    fun firstInvalidEdit(): InvalidPromptEdit? =
        catalog.pipelines.firstNotNullOfOrNull { pipeline ->
            fields(pipeline).firstNotNullOfOrNull { field ->
                problems(field).takeIf { it.isNotEmpty() && !isStoredText(field) }?.let { InvalidPromptEdit(pipeline, field, it) }
            }
        }

    /**
     * [current] with the changes made on this page. Everything else stays as it is in [current], which may differ from
     * what the page was opened with: an edit deleted elsewhere meanwhile comes back only if it was changed here.
     */
    fun mergeInto(current: PromptCustomization): PromptCustomization =
        PromptCustomization(
            merge(current.parts, original.parts, draft.parts),
            (current.tools.keys + original.tools.keys + draft.tools.keys).associateWith { id ->
                val now = current.tools[id] ?: NO_TOOL_OVERRIDES
                val from = original.tools[id] ?: NO_TOOL_OVERRIDES
                val to = draft.tools[id] ?: NO_TOOL_OVERRIDES
                PromptToolOverrides(
                    now.disabled - (from.disabled - to.disabled) + (to.disabled - from.disabled),
                    merge(now.descriptions, from.descriptions, to.descriptions),
                )
            },
        )

    private fun merge(
        current: Map<String, PromptOverride>,
        from: Map<String, PromptOverride>,
        to: Map<String, PromptOverride>,
    ): Map<String, PromptOverride> {
        val changed = (from.keys + to.keys).filter { from[it] != to[it] }.toSet()
        return current - changed + to.filterKeys { it in changed }
    }

    private companion object {
        val NO_TOOL_OVERRIDES = PromptToolOverrides()

        fun PromptCustomization.override(field: PromptField): PromptOverride? =
            when (field) {
                is PartField -> parts[field.part.id]
                is ToolField -> tools[field.pipeline.id]?.descriptions?.get(field.tool.name)
            }

        fun PromptCustomization.withOverride(
            field: PromptField,
            override: PromptOverride?,
        ): PromptCustomization =
            when (field) {
                is PartField -> {
                    PromptCustomization(parts.with(field.part.id, override), tools)
                }

                is ToolField -> {
                    val overrides = tools[field.pipeline.id] ?: NO_TOOL_OVERRIDES
                    val changed = overrides.copy(descriptions = overrides.descriptions.with(field.tool.name, override))
                    PromptCustomization(parts, tools + (field.pipeline.id to changed))
                }
            }

        fun Map<String, PromptOverride>.with(
            key: String,
            override: PromptOverride?,
        ) = if (override == null) this - key else this + (key to override)

        /** Editors only hold `\n`; a settings file edited by hand may have others. */
        fun String.withPlainLineEndings() = replace("\r\n", "\n").replace('\r', '\n')
    }
}

/** Whether every word of [query] is in the names or descriptions of the pipeline, its parts, or its tools. */
internal fun PromptPipeline.matches(query: String): Boolean {
    val words = query.split(' ', '\t').filter { it.isNotEmpty() }
    if (words.isEmpty()) return true
    val texts = listOf(group, title, description, api.name) + parts.map { it.title } + tools.map { it.name }
    return words.all { word -> texts.any { it.contains(word, ignoreCase = true) } }
}

/** The title with the group, since pipelines of different groups can have the same title. */
internal val PromptPipeline.fullTitle: String get() = "$group / $title"
