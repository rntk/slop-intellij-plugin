package dev.insight.review

import dev.insight.llm.LlmMessage
import dev.insight.llm.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptTool
import dev.insight.prompts.PromptToolPolicy
import dev.insight.prompts.Prompts

/** The texts and tool choices of one [ReviewTopicGenerator], taken from a snapshot with [TopicPipeline.prompts]. */
internal class TopicPrompts(
    val system: String,
    /** Wraps the evidence JSON. */
    val input: (String) -> String,
    val tools: PromptToolPolicy,
)

/**
 * Declares the [pipeline] of one kind of topic classification. A feature supplies its [system] part, which names the topic
 * path format and may use [ReviewPrompts.CODE_AS_DATA_VARIABLE], and gives [prompts] to its [ReviewTopicGenerator].
 *
 * Declare it as a `val` of an object and register [pipeline] with the package's prompt contributor.
 */
internal class TopicPipeline(
    id: String,
    title: String,
    group: String,
    description: String,
    private val system: PromptPart,
    /** Every tool a request may offer: the read tool, the extra ones, and those of the registry. */
    tools: List<PromptTool> = emptyList(),
    /** Creates the evidence the preview shows. */
    sample: () -> TopicSample,
) {
    val input = ReviewPrompts.inputPart(id, "What to classify, with the topics used so far, as JSON.")

    val pipeline =
        PromptPipeline(id, title, group, description, PromptApi.LLM, listOf(system, input), tools) { prompts ->
            sample().let { topicMessages(prompts(prompts), it.evidence, it.topics) }.toPromptPreview()
        }

    fun prompts(prompts: Prompts): TopicPrompts =
        TopicPrompts(prompts.reviewText(system), prompts.reviewInput(input), prompts.tools(pipeline))
}

/** What the preview of a [TopicPipeline] classifies, without a project; [topics] supplies the topics used so far. */
internal class TopicSample(
    val evidence: TopicEvidence,
    val topics: ReviewTopics = ReviewTopics(emptyList()),
)

/** The system and user message asking for one topic. */
internal fun topicMessages(
    prompts: TopicPrompts,
    evidence: TopicEvidence,
    seen: ReviewTopics,
    focus: String = "",
): List<LlmMessage> {
    val request =
        mapOf(
            "focus" to focus.take(300),
            "existing_topics" to ReviewTopicGenerator.topicVocabulary(seen),
        ) + evidence.fields
    return listOf(LlmMessage.system(prompts.system), LlmMessage.user(prompts.input(reviewJson.toJson(request))))
}
