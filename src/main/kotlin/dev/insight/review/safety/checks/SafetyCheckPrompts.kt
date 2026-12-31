package dev.insight.review.safety.checks

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.toPromptPreview
import dev.insight.model.PatchSource
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts
import dev.insight.review.safety.SafetyEvidence

/** The yes/no safety checks of Code Review and Diff Review. */
internal object SafetyCheckPrompts {
    private const val ID = "safety.checks"

    val STATE = PromptPart("$ID.state", "Context", PromptRole.STATE, "safety-checks/state.md", description = "Introduces the block.")
    val DIFF =
        PromptPart("$ID.diff", "Diff rows", PromptRole.STATE, "safety-checks/diff.md", description = "Added for a diff review.")
    val QUESTION =
        PromptPart(
            "$ID.question",
            "Question",
            PromptRole.QUESTION,
            "safety-checks/question.md",
            listOf(PromptVariable("question", "The yes/no question")),
            "Wraps each question.",
        )
    val YES = PromptPart("$ID.yes", "Yes: possible problem", PromptRole.CRITERION, "safety-checks/yes-criterion.md")
    val NO = PromptPart("$ID.no", "No: nothing to report", PromptRole.CRITERION, "safety-checks/no-criterion.md")

    val PIPELINE =
        PromptPipeline(
            ID,
            "Safety checks",
            PromptGroups.CODE_REVIEW,
            "Asks each yes/no safety question about each block of the reviewed files or diffs.",
            PromptApi.DECISIONS,
            listOf(STATE, DIFF, QUESTION, YES, NO),
        ) { prompts ->
            val evidence = checkNotNull(SafetyEvidence.of(SampleDiff))
            val request = SafetyCheckRequest(prompts)
            DecisionRequest(
                request.state(evidence, 1..evidence.rows.size),
                mapOf(safetyQuestionId(0) to request.question("Does this code delete files without asking the user first?")),
            ).toPromptPreview()
        }

    private object SampleDiff : PatchSource {
        override val path = "src/Cleanup.kt"
        override val absolutePath = "/project/src/Cleanup.kt"
        override val patch = "@@ -4,3 +4,2 @@\n fun clean(dir: File) {\n-    if (!confirm(dir)) return\n     dir.deleteRecursively()\n"
        override val previousPath: String? = null
        override val before: String? = null
        override val after: String? = null
        override val fullFileText: String? = null
        override val fingerprint = "sample"
        override val facts = listOf("modified")
    }
}

internal fun safetyQuestionId(index: Int): String = "check_${index + 1}"

/** Builds the state and questions of one request with the texts of [prompts]. */
internal class SafetyCheckRequest(
    private val prompts: Prompts,
) {
    private val criteria =
        mapOf(
            true to JsonPrimitive(prompts.text(SafetyCheckPrompts.YES)),
            false to JsonPrimitive(prompts.text(SafetyCheckPrompts.NO)),
        )

    /** The [rows] of [evidence]; a row longer than [rowChars] is cut, which the caller reports as partial coverage. */
    fun state(
        evidence: SafetyEvidence,
        rows: IntRange,
        rowChars: Int = Int.MAX_VALUE,
    ): JsonObject =
        JsonObject().apply {
            addProperty("about", prompts.text(SafetyCheckPrompts.STATE))
            if (evidence.isPatch) addProperty("diff", prompts.text(SafetyCheckPrompts.DIFF))
            addProperty("file", evidence.file.path)
            addProperty("code", rows.joinToString("\n") { "$it| ${cut(evidence.rows[it - 1], rowChars)}" })
        }

    fun question(question: String): DecisionQuestion.Noul =
        DecisionQuestion.Noul(JsonPrimitive(prompts.render(SafetyCheckPrompts.QUESTION, mapOf("question" to question))), criteria)

    private fun cut(
        row: String,
        chars: Int,
    ): String {
        if (row.length <= chars) return row
        // Never end on half of a surrogate pair, which is not valid text.
        val end = if (row[chars - 1].isHighSurrogate()) chars - 1 else chars
        return row.substring(0, end) + " … (row cut)"
    }
}

internal class SafetyCheckPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> = listOf(SafetyCheckPrompts.PIPELINE)
}
