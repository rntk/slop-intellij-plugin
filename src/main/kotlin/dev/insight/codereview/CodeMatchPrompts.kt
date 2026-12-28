package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.toPromptPreview
import dev.insight.model.RadarSymbolKind
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.Prompts
import dev.insight.review.numberedCode

/** The scoring requests of Code match. */
internal object CodeMatchPrompts {
    private const val ID = "code-review.code-match"

    val STATE =
        PromptPart("$ID.state", "Context", PromptRole.STATE, "code-match/state.md", description = "Introduces the reference and the query.")
    val DEFAULT_QUERY =
        PromptPart(
            "$ID.default-query",
            "Default query",
            PromptRole.STATE,
            "code-match/default-query.md",
            description = "Used when the query field is empty.",
        )
    val QUESTION =
        PromptPart("$ID.question", "Question", PromptRole.QUESTION, "code-match/question.md", description = "Asked about each block.")
    val MATCH = PromptPart("$ID.match", "Yes: the block matches", PromptRole.CRITERION, "code-match/match-criterion.md")
    val OTHER = PromptPart("$ID.other", "No: the block does not match", PromptRole.CRITERION, "code-match/other-criterion.md")

    val PIPELINE =
        PromptPipeline(
            ID,
            "Code match",
            PromptGroups.CODE_REVIEW,
            "Scores each block of code for how well it matches the reference code.",
            PromptApi.DECISIONS,
            listOf(STATE, DEFAULT_QUERY, QUESTION, MATCH, OTHER),
        ) { prompts ->
            val block =
                HeatBlock(
                    "src/Client.kt",
                    "/project/src/Client.kt",
                    "Client.send",
                    RadarSymbolKind.FUNCTION,
                    12..14,
                    "fun send(request: Request): Response =\n    retry(times = 3) { transport.execute(request) }\n",
                )
            val reference = CodeMatchReference("fun <T> retry(times: Int, block: () -> T): T", "retry", "src/Retry.kt")
            CodeMatchRequest(prompts, reference, effectiveMatchQuery("", prompts))
                .run { DecisionRequest(state, mapOf(heatQuestionId(0) to question(block))) }
                .toPromptPreview()
        }
}

/** The state and questions that score blocks against [reference] and [query] with the texts of [prompts]. */
internal class CodeMatchRequest(
    private val prompts: Prompts,
    reference: CodeMatchReference,
    query: String,
) {
    val state =
        JsonObject().apply {
            addProperty("about", prompts.text(CodeMatchPrompts.STATE))
            addProperty("query", query)
            add(
                "reference",
                JsonObject().apply {
                    reference.filePath?.takeIf { it.isNotBlank() }?.let { addProperty("file", it) }
                    reference.label?.takeIf { it.isNotBlank() }?.let { addProperty("declaration", it) }
                    reference.kind?.let { addProperty("kind", it.unit) }
                    addProperty(
                        "code",
                        numberedCode(reference.trimmedCode, reference.lines?.first ?: 1, maxChars = HEAT_MAX_CODE_CHARS),
                    )
                },
            )
        }

    private val criteria =
        mapOf(
            true to JsonPrimitive(prompts.text(CodeMatchPrompts.MATCH)),
            false to JsonPrimitive(prompts.text(CodeMatchPrompts.OTHER)),
        )

    fun question(block: HeatBlock): DecisionQuestion.Noul {
        val instructions =
            JsonObject().apply {
                addProperty("question", prompts.text(CodeMatchPrompts.QUESTION))
                add(
                    "block",
                    JsonObject().apply {
                        addProperty("file", block.filePath)
                        addProperty("declaration", block.name)
                        block.kind?.let { addProperty("kind", it.unit) }
                        addProperty("code", numberedCode(block.code, block.lines.first, maxChars = HEAT_MAX_CODE_CHARS))
                    },
                )
            }
        return DecisionQuestion.Noul(instructions, criteria)
    }
}
