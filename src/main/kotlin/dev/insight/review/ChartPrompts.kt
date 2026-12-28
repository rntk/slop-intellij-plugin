package dev.insight.review

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.graph.RelationKind
import dev.insight.llm.LlmMessage
import dev.insight.llm.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptTool
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts

/**
 * The [pipeline] of one review's [ChartPathSearch]. The review supplies its own read-only [tools] and says in [subject]
 * what the paths are, such as "changed files of the diff under review"; the instructions are the same for all.
 */
internal class ChartSearchPipeline(
    id: String,
    group: String,
    private val subject: String,
    tools: List<PromptTool>,
) {
    private val query =
        PromptPart(
            "$id.query",
            "Search query",
            PromptRole.USER,
            "charts/search-query.md",
            listOf(PromptVariable("query", "What the reader typed.")),
        )

    val pipeline =
        PromptPipeline(
            id,
            "Chart file search",
            group,
            "Finds the files that match what you type in the search field of Charts.",
            PromptApi.LLM,
            listOf(SYSTEM, query),
            tools,
        ) { prompts -> messages(prompts, "retry logic").toPromptPreview() }

    fun messages(
        prompts: Prompts,
        text: String,
    ): List<LlmMessage> =
        listOf(
            LlmMessage.system(prompts.reviewText(SYSTEM, mapOf("subject" to subject))),
            LlmMessage.user(prompts.render(query, mapOf("query" to text))),
        )

    companion object {
        val SYSTEM =
            PromptPart(
                "review.chart-search.system",
                "Instructions",
                PromptRole.SYSTEM,
                "charts/search-system.md",
                listOf(
                    PromptVariable("subject", "Which files are searched, such as the changed files of a diff.", required = false),
                    ReviewPrompts.CODE_AS_DATA_VARIABLE,
                ),
            )
    }
}

/** The one-line labels [TreeBriefer] writes for the links between files. */
internal object TreeBriefPrompts {
    private const val LINK_ID = "review.tree.link-brief"
    private const val OCCURRENCE_ID = "review.tree.occurrence-brief"

    val LINK = PromptPart("$LINK_ID.system", "Instructions", PromptRole.SYSTEM, "charts/link-brief.md")
    val OCCURRENCE = PromptPart("$OCCURRENCE_ID.system", "Instructions", PromptRole.SYSTEM, "charts/occurrence-brief.md")
    val FORMAT =
        PromptPart(
            "review.tree.brief-format",
            "Answer format",
            PromptRole.SYSTEM,
            "charts/brief-format.md",
            listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
            "Follows the instructions.",
        )
    private val LINK_INPUT = ReviewPrompts.inputPart(LINK_ID, "The two files and the code where one uses the other.")
    private val OCCURRENCE_INPUT = ReviewPrompts.inputPart(OCCURRENCE_ID, "The two files and the code of this use.")
    private val TOOLS = listOf(ProjectToolDefinitions.READ_FILE).asPromptTools()

    val LINK_PIPELINE =
        PromptPipeline(
            LINK_ID,
            "File link label",
            ReviewPrompts.SHARED_GROUP,
            "Says in one line how one file uses another, beside links in the Tree chart.",
            PromptApi.LLM,
            listOf(LINK, FORMAT, LINK_INPUT),
            TOOLS,
        ) { prompts ->
            linkMessages(prompts, connectionEvidence(SAMPLE_FROM, SAMPLE_TO, SAMPLE_SITE, SAMPLE_SITE.occurrences)).toPromptPreview()
        }

    val OCCURRENCE_PIPELINE =
        PromptPipeline(
            OCCURRENCE_ID,
            "Single use label",
            ReviewPrompts.SHARED_GROUP,
            "Says in one line what a single use of another file does, in the window that lists the uses of a link.",
            PromptApi.LLM,
            listOf(OCCURRENCE, FORMAT, OCCURRENCE_INPUT),
            TOOLS,
        ) { prompts ->
            val evidence = occurrenceEvidence(SAMPLE_FROM, SAMPLE_TO, SAMPLE_SITE, 0, SAMPLE_SITE.occurrences.single())
            occurrenceMessages(prompts, evidence).toPromptPreview()
        }

    fun linkMessages(
        prompts: Prompts,
        evidence: String,
    ): List<LlmMessage> = messages(prompts, LINK, LINK_INPUT, evidence)

    fun occurrenceMessages(
        prompts: Prompts,
        evidence: String,
    ): List<LlmMessage> = messages(prompts, OCCURRENCE, OCCURRENCE_INPUT, evidence)

    private fun messages(
        prompts: Prompts,
        instructions: PromptPart,
        input: PromptPart,
        evidence: String,
    ) = listOf(
        LlmMessage.system(prompts.text(instructions) + "\n" + prompts.reviewText(FORMAT)),
        LlmMessage.user(prompts.reviewInput(input)(evidence)),
    )

    private const val SAMPLE_FROM = "src/Client.kt"
    private const val SAMPLE_TO = "src/Transport.kt"
    private val SAMPLE_SITE by lazy {
        TreeConnectionSite(
            14,
            3,
            listOf(
                TreeConnectionOccurrence(
                    RelationKind.CALL,
                    14,
                    3,
                    CodeSnippet(13, 14, listOf("fun send(request: Request) =", "    transport.execute(request)")),
                    CodeSnippet(3, 3, listOf("fun execute(request: Request): Response")),
                ),
            ),
        )
    }
}

/** Fingerprints of the prompts a brief was written with, which its site caches; empty without edits. */
internal data class BriefVersion(
    val link: String,
    val occurrence: String,
) {
    companion object {
        val DEFAULT = BriefVersion("", "")

        fun of(prompts: Prompts) =
            BriefVersion(prompts.fingerprint(TreeBriefPrompts.LINK_PIPELINE), prompts.fingerprint(TreeBriefPrompts.OCCURRENCE_PIPELINE))
    }
}
