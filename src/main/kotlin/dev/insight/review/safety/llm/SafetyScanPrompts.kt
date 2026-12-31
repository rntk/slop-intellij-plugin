package dev.insight.review.safety.llm

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.llm.LlmMessage
import dev.insight.llm.toPromptPreview
import dev.insight.model.CodeFile
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewPrompts
import dev.insight.review.combinedPreview
import dev.insight.review.reviewText
import dev.insight.review.safety.SafetyEvidence

/** What a finding is about. [id] becomes the finding's rule, which its triage is saved under, so never change one. */
internal enum class SafetyCategory(
    val id: String,
    val description: String,
) {
    INJECTION("injection", "untrusted text reaches a query, command, template, markup or evaluator"),
    ACCESS_CONTROL("access-control", "authentication or authorization is missing, wrong or can be bypassed"),
    SECRETS("secrets", "credentials or keys are in code, logs or other exposed places"),
    CRYPTOGRAPHY("cryptography", "weak, missing or misused cryptography or randomness"),
    DESERIALIZATION("deserialization", "untrusted data is deserialized unsafely"),
    SSRF("ssrf", "untrusted input chooses where a request goes"),
    PATH_TRAVERSAL("path-traversal", "untrusted input chooses a file outside the intended directory"),
    UNSAFE_CONFIGURATION("unsafe-configuration", "a dependency, permission, default or setting is unsafe"),
    DATA_EXPOSURE("data-exposure", "user data is leaked, logged or sent somewhere it should not go"),
    DATA_LOSS("data-loss", "user data can be deleted or overwritten by mistake"),
    DATA_CORRUPTION("data-corruption", "user data can become wrong or inconsistent"),
    PARTIAL_FAILURE("partial-failure", "a failure halfway loses data or leaves it half written"),
    RACE_CONDITION("race-condition", "concurrent work can break a check, data or a safeguard"),
    MISSING_CONFIRMATION("missing-confirmation", "a destructive step has no confirmation, backup or undo"),
    REMOVED_SAFEGUARD("removed-safeguard", "a change removes or weakens an existing protection"),
    OTHER("other", "another security or data safety problem"),
}

/** The scan of reviewed files for security problems and for code that can harm user data. */
internal object SafetyScanPrompts {
    private const val ID = "review.safety-scan"

    val SYSTEM =
        PromptPart(
            "$ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "safety/scan-system.md",
            listOf(
                ReviewPrompts.CODE_AS_DATA_VARIABLE,
                PromptVariable("categories", "The categories a finding can have, one per line."),
            ),
            "The reviewed code follows as JSON, with the reader's focus when there is one.",
        )
    val RETRY =
        PromptPart(
            "$ID.retry",
            "Unusable answer",
            PromptRole.USER,
            "safety/scan-retry.md",
            listOf(PromptVariable("problem", "What is wrong with the answer.")),
            "Sent when the answer is not in the required format.",
        )

    /**
     * The message with the code is not a part: coverage is measured by parsing it, and an edited text around the JSON
     * would make rows that were sent look missing.
     */
    val PIPELINE =
        PromptPipeline(
            ID,
            "Safety scan",
            ReviewPrompts.SHARED_GROUP,
            "Looks for security problems and for code that can lose, damage or leak user data.",
            PromptApi.LLM,
            listOf(SYSTEM, RETRY),
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
        ) { prompts ->
            val evidence = checkNotNull(SafetyEvidence.of(SAMPLE_FILE))
            val parts = evidence.units().map { SafetyPiece(it.evidence, it.rows) }
            combinedPreview(
                "file" to safetyScanMessages(prompts, parts, "Data loss").toPromptPreview(),
                "unusable answer" to listOf(LlmMessage.user(safetyRetryNote(prompts, "it is not a JSON object"))).toPromptPreview(),
            )
        }
}

internal class SafetyPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> = listOf(SafetyScanPrompts.PIPELINE)
}

/** Rows of one file in a request, each cut to [rowChars]; smaller than a unit once a request was too large. */
internal data class SafetyPiece(
    val evidence: SafetyEvidence,
    val rows: IntRange,
    val rowChars: Int = Int.MAX_VALUE,
) {
    val path: String get() = evidence.file.path
    val lines: List<String> get() = evidence.rows.subList(rows.first - 1, rows.last)
    val blank: Boolean get() = lines.all { it.isBlank() }
    val chars: Int get() = lines.sumOf { minOf(it.length, rowChars) + 1 }
    val cutRows: List<Int> get() = rows.filter { evidence.rows[it - 1].length > rowChars }

    /** Every row with its number, in the form the evidence parser matches against the source. */
    fun numbered(): String =
        lines
            .mapIndexed { index, line -> "${rows.first + index}|${cut(line)}" }
            .joinToString("\n")

    private fun cut(line: String): String {
        if (line.length <= rowChars) return line
        // Half a surrogate pair would reach the model as a broken character.
        val end = if (line[rowChars - 1].isHighSurrogate()) rowChars - 1 else rowChars
        return "${line.take(end)}… [${line.length - end} more characters]"
    }
}

/** The whole request for [pieces]. The user message is JSON from its first character, or its rows would not be recognised. */
internal fun safetyScanMessages(
    prompts: Prompts,
    pieces: List<SafetyPiece>,
    focus: String?,
): List<LlmMessage> {
    val categories = SafetyCategory.entries.joinToString("\n") { "  - ${it.id}: ${it.description}" }
    val input =
        JsonObject().apply {
            focus?.trim()?.takeIf { it.isNotEmpty() }?.let { addProperty("focus", it) }
            add("files", JsonArray().apply { pieces.forEach { add(it.json()) } })
        }
    return listOf(
        LlmMessage.system(prompts.reviewText(SafetyScanPrompts.SYSTEM, mapOf("categories" to categories))),
        LlmMessage.user(input.toString()),
    )
}

internal fun safetyRetryNote(
    prompts: Prompts,
    problem: String,
): String = prompts.render(SafetyScanPrompts.RETRY, mapOf("problem" to problem))

private fun SafetyPiece.json() =
    JsonObject().apply {
        addProperty("path", path)
        evidence.file.facts
            .takeIf { it.isNotEmpty() }
            ?.let { addProperty("about", it.joinToString()) }
        addProperty("rows", "${rows.first}-${rows.last} of ${evidence.rows.size}")
        addProperty(if (evidence.isPatch) "patch" else "code", numbered())
    }

private val SAMPLE_FILE =
    CodeFile(
        "src/Export.kt",
        "/project/src/Export.kt",
        """
        fun export(target: Path, notes: List<Note>) {
            Files.deleteIfExists(target)
            Files.writeString(target, encode(notes))
        }
        """.trimIndent() + "\n",
    )
