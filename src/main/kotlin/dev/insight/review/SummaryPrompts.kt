package dev.insight.review

import dev.insight.agent.asPromptTools
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmTool
import dev.insight.llm.clipLine
import dev.insight.llm.toPromptPreview
import dev.insight.model.ReviewSource
import dev.insight.model.SummaryKind
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptPreview
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts

/** The prompt parts every summary tree shares: diff and code summaries, their topic summaries, and Deep topics. */
internal object SummaryPrompts {
    /** Shared writing policy for source and diff summaries at every level of the tree. */
    val WRITING =
        PromptPart(
            "review.summary.writing",
            "Writing style",
            PromptRole.SYSTEM,
            "review-summary-writing.md",
            description = "Length, tone and level of detail of every summary.",
        )

    /** How a summary is split into segments, shared by every request. */
    val SEGMENTS =
        PromptPart(
            "review.summary.segments",
            "Splitting into cited segments",
            PromptRole.SYSTEM,
            "review-summary-segments.md",
            description = "Lets each part of a summary link to its source.",
        )

    /** Citations of a leaf's own evidence lines. */
    val LEAF_CITATIONS =
        PromptPart(
            "review.summary.leaf-citations",
            "Citing lines",
            PromptRole.SYSTEM,
            "review-leaf-citations.md",
            description = "For summaries written directly from code or diffs.",
        )

    /** Citations of the children's claims, which link a summary to the summaries it condenses. */
    val BRANCH_CITATIONS =
        PromptPart(
            "review.summary.branch-citations",
            "Citing other summaries",
            PromptRole.SYSTEM,
            "review-branch-citations.md",
            description = "For summaries of folders and topics, which are written from the summaries beneath them.",
        )

    val TOPICS =
        PromptPart(
            "review.summary.topics",
            "Topic instructions",
            PromptRole.SYSTEM,
            "review-topic-summary.md",
            description = "Added when summarizing topics or groups instead of folders.",
        )

    /** Added to every system prompt of a run started from a search query. */
    val QUERY =
        PromptPart(
            "review.summary.query",
            "Search query context",
            PromptRole.SYSTEM,
            "review-summary-query.md",
            listOf(PromptVariable("query", "What the reader searched for.")),
            "Added when summaries are generated from a search.",
        )

    /** Follows the evidence of a request that offers a tool, as its answer cannot be constrained by a schema. */
    val JSON_ONLY =
        PromptPart(
            "review.summary.json-only",
            "Answer format after reading more",
            PromptRole.USER,
            "review-summary-json-only.md",
            description = "Added after the evidence when the model may read the rest of a long file.",
        )

    /** The variables of a pipeline's opening part; [SummaryPipeline] fills them in. */
    val OPENING_VARIABLES =
        listOf(
            ReviewPrompts.CODE_AS_DATA_VARIABLE,
            PromptVariable("SUMMARY_JSON_SHAPE", "The JSON format of the answer, which the plugin reads."),
        )
}

/** The focus line after cacheable summary instructions, before optional query context; empty without a focus. */
internal fun summaryFocusLine(focus: String): String = if (focus.isEmpty()) "" else "\n\nThe user asked to focus on: ${focus.clipLine(300)}"

/**
 * The system prompt of a summary request: [opening], the shared writing rules, the [instructions] and [citations] for the
 * kind of node, then what is specific to the run: its [context], which brings its own separators, and its [focus]. Fixed text
 * comes first, so that it stays cached across runs.
 */
internal fun summarySystem(
    prompts: Prompts,
    opening: String,
    instructions: String,
    citations: PromptPart,
    context: String = "",
    focus: String = "",
): String =
    listOf(
        opening,
        prompts.text(SummaryPrompts.WRITING),
        prompts.text(SummaryPrompts.SEGMENTS),
        instructions,
        prompts.text(citations),
    ).joinToString("\n") + context + summaryFocusLine(focus)

/**
 * Declares the [pipeline] of one kind of summary tree and composes its system prompts. A feature supplies the parts that
 * are its own: the [opening], with [SummaryPrompts.OPENING_VARIABLES], and the instructions for a [leaf] (a file, part or
 * symbol) and a [branch] (a folder). Its [SummaryEvidence] returns this as `pipeline` and calls [leafSystem] and [branchSystem].
 *
 * Declare it as a `val` of an object and register [pipeline] with the package's prompt contributor.
 */
internal class SummaryPipeline(
    id: String,
    title: String,
    group: String,
    description: String,
    private val opening: PromptPart,
    private val leaf: PromptPart,
    private val branch: PromptPart,
    /** Reads on in evidence that was cut, when the pipeline has such a tool. */
    readTool: LlmTool? = null,
    /** Whether the tree has only topics, and runs never start from a search query. */
    private val topicsOnly: Boolean = false,
    /** Creates the evidence the preview shows. */
    private val sample: () -> SummarySample,
) {
    val input = ReviewPrompts.inputPart(id, "The files, folders or topics to summarize, as JSON.")

    val pipeline =
        PromptPipeline(
            id,
            title,
            group,
            description,
            PromptApi.LLM,
            listOfNotNull(
                opening,
                SummaryPrompts.WRITING,
                SummaryPrompts.SEGMENTS,
                leaf,
                SummaryPrompts.LEAF_CITATIONS,
                branch,
                SummaryPrompts.BRANCH_CITATIONS,
                SummaryPrompts.TOPICS,
                SummaryPrompts.QUERY.takeUnless { topicsOnly },
                input,
                SummaryPrompts.JSON_ONLY.takeIf { readTool != null },
            ),
            listOfNotNull(readTool).asPromptTools(),
            ::preview,
        )

    fun leafSystem(
        prompts: Prompts,
        context: String = "",
        focus: String = "",
    ): String = summarySystem(prompts, openingText(prompts), prompts.text(leaf), SummaryPrompts.LEAF_CITATIONS, context, focus)

    fun branchSystem(
        prompts: Prompts,
        context: String = "",
        focus: String = "",
    ): String = summarySystem(prompts, openingText(prompts), prompts.text(branch), SummaryPrompts.BRANCH_CITATIONS, context, focus)

    private fun openingText(prompts: Prompts) = prompts.reviewText(opening, mapOf("SUMMARY_JSON_SHAPE" to SUMMARY_JSON_SHAPE))

    private fun preview(prompts: Prompts): PromptPreview {
        val sample = sample()
        val requests = SummaryRequests(prompts, sample.evidence, sample.options)
        val topics = sampleSummaries(buildTopicSummaryTree(ReviewTopics(sample.files, sample.files.associate { it.path to SAMPLE_TOPIC })))
        val systems = requests.systems(topics.tree, query = if (topicsOnly) "" else "How are failed requests retried?")

        fun request(
            summaries: ReviewSummaries,
            kind: SummaryBatchKind,
        ): PromptPreview {
            val leaf = kind == SummaryBatchKind.LEAF
            val node = summaries.tree.nodes.last { it.children.isEmpty() == leaf }
            return listOf(LlmMessage.system(systems.of(kind)), LlmMessage.user(requests.user(listOf(node), summaries))).toPromptPreview()
        }
        val files = request(topics, SummaryBatchKind.LEAF)
        val branches =
            listOfNotNull(
                if (topicsOnly) {
                    null
                } else {
                    "folder" to request(sampleSummaries(buildSummaryTree(sample.files)), SummaryBatchKind.BRANCH)
                },
                "topic" to request(topics, SummaryBatchKind.TOPIC_BRANCH),
            )
        val reading =
            if (pipeline.tools.isEmpty()) {
                emptyList()
            } else {
                val node = topics.tree.nodes.last { it.children.isEmpty() }
                listOf(
                    "long file" to listOf(LlmMessage.user(requests.toolUser(requests.user(listOf(node), topics)))).toPromptPreview(),
                )
            }
        return combinedPreview("file" to files, *(reading + branches).toTypedArray())
    }

    private companion object {
        const val SAMPLE_TOPIC = "Networking > Retries"

        fun sampleSummaries(tree: ReviewSummaryTree) =
            ReviewSummaries(
                tree,
                tree.nodes
                    .filter { it.kind == SummaryKind.FILE }
                    .associate { it.id to Summary(listOf(SummarySegment("Retries failed requests.", listOf(SummarySource.Rows(1, 1))))) },
            )
    }
}

/** What the preview of a [SummaryPipeline] summarizes: at least two small [files] of one folder, without a project. */
internal class SummarySample(
    val files: List<ReviewSource>,
    val evidence: SummaryEvidence,
    val options: ReviewSummaryOptions = ReviewSummaryOptions(),
)
