package dev.insight.review

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.insight.llm.clipLine
import dev.insight.model.SummaryKind
import dev.insight.prompts.Prompts

/** Builds the texts of summary requests about [evidence] with [prompts], for [ReviewSummarizer] and for previews. */
internal class SummaryRequests(
    private val prompts: Prompts,
    private val evidence: SummaryEvidence,
    private val options: ReviewSummaryOptions,
) {
    /** The system prompts of one run. */
    class Systems(
        val leaf: String,
        val branch: String,
        val topic: String,
    ) {
        fun of(kind: SummaryBatchKind): String =
            when (kind) {
                SummaryBatchKind.LEAF -> leaf
                SummaryBatchKind.BRANCH -> branch
                SummaryBatchKind.TOPIC_BRANCH -> topic
            }
    }

    /** Wraps encoded evidence in the pipeline's user prompt. */
    val input: (String) -> String = prompts.reviewInput(evidence.pipeline.input)

    /** [query] is context a search adds; [instructions] are the user's for this run, kept in full with their paragraphs. */
    fun systems(
        tree: ReviewSummaryTree,
        focus: String = "",
        query: String = "",
        instructions: String = "",
    ): Systems {
        val context =
            if (query.isBlank()) "" else "\n\n" + prompts.render(SummaryPrompts.QUERY, mapOf("query" to query.clipLine(2_000)))
        val custom =
            instructions
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { "\n\nUser instructions for this summary generation:\n$it" }
                .orEmpty()
        val topics = evidence.branchSystem(prompts, "") + "\n\n" + prompts.text(SummaryPrompts.TOPICS) + summaryFocusLine(focus)
        return Systems(
            leaf = evidence.leafSystem(prompts, tree, focus) + context + custom,
            branch = evidence.branchSystem(prompts, focus) + context + custom,
            topic = topics + context + custom,
        )
    }

    /** The user message asking for [batch]; [rejected] says by node id why its last answer was not accepted. */
    fun user(
        batch: List<SummaryNode>,
        summaries: ReviewSummaries,
        rejected: Map<Int, String> = emptyMap(),
    ): String = input(ReviewSummaryCodec.encode(batch.mapIndexed { index, node -> item(index + 1, node, summaries, rejected[node.id]) }))

    /** [user] for a request that offers a tool. */
    fun toolUser(user: String): String = "$user\n\n${prompts.text(SummaryPrompts.JSON_ONLY)}"

    /** What the model sees of one node: a leaf's numbered evidence, or a branch's children with their claims, and why its last answer was [rejected]. */
    private fun item(
        position: Int,
        node: SummaryNode,
        summaries: ReviewSummaries,
        rejected: String?,
    ) = JsonObject().apply {
        addProperty("id", position)
        addProperty("kind", node.requestKind)
        evidence.evidenceKind(node)?.let { addProperty("evidence_kind", it) }
        if (node.isTopicBranch) {
            addProperty("topic_path", node.path)
        } else {
            addProperty("location", node.location)
        }
        if (node.children.isEmpty()) {
            evidence.describe(node, this, options.patchChars)
        } else {
            addProperty("files", node.files.size)
            evidence.describeBranch(node, this)
            add(
                "children",
                JsonArray().apply {
                    node.children.forEachIndexed { index, id ->
                        val child = summaries.tree[id]
                        add(
                            JsonObject().apply {
                                addProperty("child", "C${index + 1}")
                                addProperty("kind", child.requestKind)
                                evidence.evidenceKind(child)?.let { addProperty("evidence_kind", it) }
                                if (child.isTopicBranch) addProperty("topic_path", child.path)
                                addProperty("label", child.label)
                                summaries.summary(id)?.let { add("claims", it.claimsJson(index, labeled = true)) }
                            },
                        )
                    }
                },
            )
        }
        rejected?.let { addProperty("previous_answer_rejected", it) }
    }
}

private val SummaryNode.requestKind: String
    get() = if (isTopicBranch && kind == SummaryKind.DIRECTORY) "topic" else kind.id
