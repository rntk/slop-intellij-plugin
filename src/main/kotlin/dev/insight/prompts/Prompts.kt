package dev.insight.prompts

import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * The prompt texts and tool choices in effect: the bundled defaults with a user's [customization] applied. Workflows and
 * prompt builders receive it as a parameter; only service and UI code obtains it, from `configuredPrompts()`.
 *
 * It is an immutable snapshot. Take one per chat turn or background job and use it throughout, so an edit made meanwhile
 * applies to the next one. Tests use [BUNDLED], or this constructor with a customization.
 *
 * A stored text that is no longer valid, for example because an upgrade removed a variable, is ignored in favor of the
 * default and reported to [onInvalid] on each use. It is called with the part id, or `pipeline id/tool name`.
 */
class Prompts(
    val customization: PromptCustomization = PromptCustomization.EMPTY,
    private val onInvalid: (id: String, problems: List<PromptProblem>) -> Unit = { _, _ -> },
) {
    /** By pipeline id. A snapshot never changes, and caches ask for the same fingerprint on every lookup. */
    private val fingerprints = ConcurrentHashMap<String, String>()

    /** The text of [part] with its placeholders unfilled; for a part without variables, the final text. */
    fun text(part: PromptPart): String = override(part) ?: part.default

    /**
     * The text of [part] with [values] filled in, which must name exactly its variables. Values are inserted literally:
     * a `{{x}}` inside one stays as it is.
     */
    fun render(
        part: PromptPart,
        values: Map<String, String> = emptyMap(),
    ): String {
        val declared = part.variables.mapTo(LinkedHashSet()) { it.name }
        require(values.keys == declared) { "Prompt part '${part.id}' takes $declared, not ${values.keys}" }
        // The default must use every variable; an edited text may leave out optional ones.
        return override(part)?.let { PromptTemplates.substitute(it, values) } ?: PromptTemplates.render(part.resource, values)
    }

    /** Which tools of [pipeline] are on, and how they are described. Apply it with `applyTo` in the `agent` package. */
    fun tools(pipeline: PromptPipeline): PromptToolPolicy {
        val overrides = customization.tools[pipeline.id] ?: return PromptToolPolicy.DEFAULT
        val disabled = pipeline.tools.filter { !it.required && it.name in overrides.disabled }.mapTo(LinkedHashSet()) { it.name }
        val descriptions = LinkedHashMap<String, String>()
        for (tool in pipeline.tools) {
            val text = overrides.descriptions[tool.name]?.text ?: continue
            val problems = tool.validate(text)
            when {
                problems.isNotEmpty() -> onInvalid("${pipeline.id}/${tool.name}", problems)
                text != tool.description -> descriptions[tool.name] = text
            }
        }
        return PromptToolPolicy(disabled, descriptions)
    }

    /**
     * Identifies the customizations that affect requests of [pipeline]; empty when there are none. It depends on their
     * content only, so it is the same across snapshots and IDE restarts. See [cacheKey].
     */
    fun fingerprint(pipeline: PromptPipeline): String =
        if (customization.isEmpty) "" else fingerprints.computeIfAbsent(pipeline.id) { computeFingerprint(pipeline) }

    private fun computeFingerprint(pipeline: PromptPipeline): String {
        val policy = tools(pipeline)
        val changes =
            pipeline.parts.flatMap { part ->
                override(part)?.takeIf { it != part.default }?.let { listOf("part", part.id, it) }.orEmpty()
            } +
                policy.disabled.flatMap { listOf("disabled", it) } +
                policy.descriptions.flatMap { (name, text) -> listOf("description", name, text) }
        return if (changes.isEmpty()) "" else promptHash(*changes.toTypedArray())
    }

    /** [key] for caching answers of [pipeline]: unchanged by default, and different for each customization. */
    fun cacheKey(
        pipeline: PromptPipeline,
        key: String,
    ): String = fingerprint(pipeline).let { if (it.isEmpty()) key else "$key\u0000$it" }

    private fun override(part: PromptPart): String? {
        val text = customization.parts[part.id]?.text ?: return null
        val problems = part.validate(text)
        if (problems.isEmpty()) return text
        onInvalid(part.id, problems)
        return null
    }

    companion object {
        /** The defaults, without any customization. Needs no IDE. */
        val BUNDLED = Prompts()
    }
}

/**
 * The tool customizations in effect for one pipeline. It names only tools the pipeline declares, and [disabled] never
 * names a required one, so every other tool passes through.
 */
class PromptToolPolicy internal constructor(
    val disabled: Set<String>,
    /** Edited descriptions by tool name; other tools keep the description of their definition. */
    val descriptions: Map<String, String>,
) {
    val isDefault: Boolean get() = disabled.isEmpty() && descriptions.isEmpty()

    fun isEnabled(tool: String): Boolean = tool !in disabled

    /** The description the model sees. */
    fun description(tool: PromptTool): String = descriptions[tool.name] ?: tool.description

    companion object {
        /** Changes nothing. */
        val DEFAULT = PromptToolPolicy(emptySet(), emptyMap())
    }
}

/** Hex SHA-256 of [parts], each followed by a NUL. This package is in the lowest layer, so it cannot use `core.Hashing`. */
internal fun promptHash(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    parts.forEach {
        digest.update(it.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    return HexFormat.of().formatHex(digest.digest())
}
