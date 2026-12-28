package dev.insight.prompts

/**
 * A tool a [PromptPipeline] offers the model. Users can disable it, unless it is [required] because the workflow cannot
 * do its job without it, and reword its [description]. Create it from the tool's real definition with
 * `LlmTool.asPromptTool()` in the `agent` package, so that the description is written once.
 */
data class PromptTool(
    val name: String,
    val description: String,
    val required: Boolean = false,
) {
    /** Why [text] cannot replace [description]; empty when it can. */
    fun validate(text: String): List<PromptProblem> = if (text.isBlank()) listOf(PromptProblem.Blank) else emptyList()
}

enum class PromptApi { LLM, DECISIONS }

/** Common [PromptPipeline.group] names. A feature that fits none of them may use its own. */
object PromptGroups {
    const val CHATS = "Chats"
    const val CODE_REVIEW = "Code Review"
    const val DIFF_REVIEW = "Diff Review"
    const val CANVAS = "Canvas"
}

/**
 * Everything users can customize about one kind of request: a section of the prompt settings. It describes the request
 * only; the feature's own code builds it from a [Prompts] snapshot.
 *
 * A feature declares its pipelines in its own package and registers them with a [PromptContributor].
 */
class PromptPipeline(
    /** The storage key of the tool customizations; the rules of [PromptPart.id] apply. */
    val id: String,
    val title: String,
    /** The settings tree node the pipeline is listed under, see [PromptGroups]. */
    val group: String,
    /** One or two sentences on what the request is for. */
    val description: String,
    val api: PromptApi,
    /** In the order the request uses them. */
    val parts: List<PromptPart>,
    val tools: List<PromptTool> = emptyList(),
    private val preview: (Prompts) -> PromptPreview,
) {
    init {
        requirePromptId(id)
        require(title.isNotBlank() && group.isNotBlank()) { "Prompt pipeline '$id' needs a title and a group" }
        require(parts.isNotEmpty()) { "Prompt pipeline '$id' has no parts" }
        require(parts.distinctBy { it.id }.size == parts.size) { "Prompt pipeline '$id' repeats a part" }
        require(tools.distinctBy { it.name }.size == tools.size) { "Prompt pipeline '$id' repeats a tool" }
    }

    /**
     * The request for sample data with the texts of [prompts]. It must call the functions production builds the request
     * with, so that it cannot drift from what is sent.
     */
    fun preview(prompts: Prompts): PromptPreview = preview.invoke(prompts)

    /** The tools [prompts] leave on, with the descriptions the model sees; null for a pipeline without tools. */
    fun toolsPreview(prompts: Prompts): PromptBlock? {
        if (tools.isEmpty()) return null
        val policy = prompts.tools(this)
        val enabled = tools.filter { policy.isEnabled(it.name) }
        return PromptBlock("Tools", enabled.joinToString("\n\n") { "${it.name}: ${policy.description(it)}" }.ifEmpty { "(none)" })
    }

    override fun toString(): String = "PromptPipeline($id)"
}

/** A sample request as labelled texts. `toPromptPreview()` makes one from LLM messages or from a Decisions request. */
data class PromptPreview(
    val blocks: List<PromptBlock>,
)

data class PromptBlock(
    /** Such as "System", "User" or "Request JSON". */
    val label: String,
    val text: String,
)
