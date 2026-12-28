package dev.insight.prompts

/**
 * A `{{name}}` placeholder of a [PromptPart]. An edited text must keep the [required] ones and may drop the others; the
 * bundled default uses all of them.
 */
data class PromptVariable(
    val name: String,
    /** What the placeholder stands for, shown next to the editor. */
    val description: String,
    val required: Boolean = true,
) {
    init {
        require(name.matches(NAME)) { "Invalid prompt variable name: '$name'" }
    }

    private companion object {
        val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

/** Where a [PromptPart] goes in the request. [STATE], [QUESTION] and [CRITERION] are parts of a Decisions request. */
enum class PromptRole { SYSTEM, USER, STATE, QUESTION, CRITERION }

/**
 * One text users can edit. Its default is the bundled file `prompts/`[resource]; read the text in effect with
 * [Prompts.text] or [Prompts.render], never from here.
 *
 * Declare a part once, as a `val` in the package that owns it. Several pipelines may list the same part: it then has one
 * override, which applies to all of them. [id] is the storage key of that override, so never change it; use dotted
 * lowercase words such as `code-review.heatmap.state`.
 */
data class PromptPart(
    val id: String,
    val title: String,
    val role: PromptRole,
    val resource: String,
    val variables: List<PromptVariable> = emptyList(),
    /** What the text is for, shown in the settings when [title] is not enough. */
    val description: String = "",
    /** Whether an edited text may be blank, for parts the request makes sense without. */
    val allowBlank: Boolean = false,
) {
    init {
        requirePromptId(id)
        require(title.isNotBlank()) { "Prompt part '$id' needs a title" }
        require(variables.distinctBy { it.name }.size == variables.size) { "Prompt part '$id' repeats a variable" }
    }

    /** The bundled text. Throws when the resource is missing. */
    val default: String get() = PromptTemplates.load(resource)

    /** Why [text] cannot replace the default; empty when it can. */
    fun validate(text: String): List<PromptProblem> {
        val used = PromptTemplates.placeholders(text)
        val declared = variables.mapTo(HashSet()) { it.name }
        return buildList {
            if (text.isBlank() && !allowBlank) add(PromptProblem.Blank)
            used.filter { it !in declared }.forEach { add(PromptProblem.UnknownVariable(it)) }
            variables.filter { it.required && it.name !in used }.forEach { add(PromptProblem.MissingVariable(it.name)) }
        }
    }

    /** Fails unless the bundled text loads, is valid, and uses every declared variable, optional ones included. */
    internal fun checkDefault() {
        val problems = validate(default)
        check(problems.isEmpty()) { "The default of prompt part '$id' is invalid: ${problems.joinToString { it.message }}" }
        val unused = variables.map { it.name } - PromptTemplates.placeholders(default)
        check(unused.isEmpty()) { "The default of prompt part '$id' does not use $unused" }
    }
}

/** One reason an edited text cannot be used. */
sealed interface PromptProblem {
    val message: String

    data object Blank : PromptProblem {
        override val message = "The text must not be blank"
    }

    data class UnknownVariable(
        val name: String,
    ) : PromptProblem {
        override val message get() = "Unknown placeholder {{$name}}"
    }

    data class MissingVariable(
        val name: String,
    ) : PromptProblem {
        override val message get() = "The placeholder {{$name}} is required"
    }
}

private val PROMPT_ID = Regex("[a-z0-9]+(?:[.-][a-z0-9]+)*")

internal fun requirePromptId(id: String) {
    require(id.matches(PROMPT_ID)) { "Invalid prompt id '$id': use lowercase words separated by dots or dashes" }
}
