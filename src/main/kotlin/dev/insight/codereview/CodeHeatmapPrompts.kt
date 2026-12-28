package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.toPromptPreview
import dev.insight.model.RadarSymbolKind
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.Prompts
import dev.insight.review.numberedCode

/** The Code heatmap's scoring requests, and the example to copy for other Decisions pipelines. */
internal object CodeHeatmapPrompts {
    private const val ID = "code-review.heatmap"

    val STATE =
        PromptPart("$ID.state", "Context", PromptRole.STATE, "code-heatmap/state.md", description = "Introduces the blocks and the query.")
    val QUESTION =
        PromptPart("$ID.question", "Question", PromptRole.QUESTION, "code-heatmap/question.md", description = "Asked about each block.")
    val MATCH = PromptPart("$ID.match", "Yes: the block matches", PromptRole.CRITERION, "code-heatmap/match-criterion.md")
    val OTHER = PromptPart("$ID.other", "No: the block does not match", PromptRole.CRITERION, "code-heatmap/other-criterion.md")

    val PIPELINE =
        PromptPipeline(
            ID,
            "Code heatmap",
            PromptGroups.CODE_REVIEW,
            "Scores each block of code for how likely it is what the reader's query describes.",
            PromptApi.DECISIONS,
            listOf(STATE, QUESTION, MATCH, OTHER),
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
            HeatmapRequest(prompts, "Where are failed requests retried?")
                .run { DecisionRequest(state, mapOf(heatQuestionId(0) to question(block))) }
                .toPromptPreview()
        }
}

/** The state and questions that score blocks against [query] with the texts of [prompts]. */
internal class HeatmapRequest(
    private val prompts: Prompts,
    private val query: String,
) {
    val state = JsonObject().apply { addProperty("about", prompts.text(CodeHeatmapPrompts.STATE)) }

    private val criteria =
        mapOf(
            true to JsonPrimitive(prompts.text(CodeHeatmapPrompts.MATCH)),
            false to JsonPrimitive(prompts.text(CodeHeatmapPrompts.OTHER)),
        )

    fun question(block: HeatBlock): DecisionQuestion.Noul {
        val instructions =
            JsonObject().apply {
                addProperty("query", query)
                addProperty("question", prompts.text(CodeHeatmapPrompts.QUESTION))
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

internal class CodePromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> =
        listOf(
            CodeChatPrompts.REVIEW,
            CodeChatPrompts.WALL_FILE,
            CodeChatPrompts.WALL,
            CodeTopicPrompts.TOPICS.pipeline,
            CodeSummaryPrompts.SUMMARIES.pipeline,
            CodeTopicPrompts.DEEP.pipeline,
            CodeSummaryPrompts.DEEP.pipeline,
            CodeHeatmapPrompts.PIPELINE,
            HeatChatPipeline.HEATMAP.pipeline,
            CodeMatchPrompts.PIPELINE,
            HeatChatPipeline.MATCH.pipeline,
            CodePagePrompts.ATOMS_CHAT.pipeline,
            CodePagePrompts.CHART_SEARCH.pipeline,
        )
}
