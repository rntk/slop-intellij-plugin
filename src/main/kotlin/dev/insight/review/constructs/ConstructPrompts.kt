package dev.insight.review.constructs

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.chat.ChatPrompts
import dev.insight.chat.chatMessages
import dev.insight.chat.question
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.toPromptPreview
import dev.insight.llm.toPromptPreview
import dev.insight.model.CodeFile
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.review.ReviewPrompts
import dev.insight.review.TopicPipeline
import dev.insight.review.TopicSample

private const val GROUP = "Constructs"
private const val SAMPLE_QUESTION = "Is this failure handled?"

/** The chat about the constructs of a file or about one occurrence; also continues an answer of [ConstructAnswerPrompts]. */
internal object ConstructChatPrompts {
    private const val ID = "constructs.chat"

    val SYSTEM =
        PromptPart(
            "$ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "construct-chat-system.md",
            description = "The code asked about follows it.",
        )
    val QUESTION = ChatPrompts.questionPart(ID)

    val PIPELINE =
        PromptPipeline(
            ID,
            "Construct chat",
            GROUP,
            "Answers questions about the constructs of a file or a single occurrence, and follow-ups to earlier answers.",
            PromptApi.LLM,
            listOf(SYSTEM, QUESTION),
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
        ) { prompts ->
            val target = ConstructChatTarget(ConstructChatScope.Occurrence(SAMPLE_FILE, SAMPLE_RANGE), SAMPLE_SOURCE, isDiff = false)
            chatMessages(constructChatPrompt(target, prompts), prompts.question(QUESTION)(SAMPLE_QUESTION)).toPromptPreview()
        }
}

/** One question asked about each occurrence separately. */
internal object ConstructAnswerPrompts {
    private const val ID = "constructs.answers"

    val SYSTEM =
        PromptPart(
            "$ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "construct-batch-chat-system.md",
            description = "The occurrence asked about follows it.",
        )
    val QUESTION =
        PromptPart(
            "$ID.question",
            "Question",
            PromptRole.USER,
            "chat-question.md",
            listOf(PromptVariable("question", "What the reader typed.")),
            "Wraps the question sent with each occurrence.",
        )

    val PIPELINE =
        PromptPipeline(
            ID,
            "Construct answers",
            GROUP,
            "Answers one question separately for each listed occurrence.",
            PromptApi.LLM,
            listOf(SYSTEM, QUESTION),
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
        ) { prompts ->
            batchChatMessages(buildBatchChatCase(SAMPLE_FILE, SAMPLE_RANGE, SAMPLE_SOURCE, isDiff = false), SAMPLE_QUESTION, prompts)
                .toPromptPreview()
        }
}

/** Scores occurrences for how likely the answer to the reader's question is yes. */
internal object ConstructRankingPrompts {
    private const val ID = "constructs.ranking"

    val STATE =
        PromptPart(
            "$ID.state",
            "Context",
            PromptRole.STATE,
            "constructs/ranking-state.md",
            description = "Introduces the occurrences and how they are shown.",
        )
    val QUESTION =
        PromptPart(
            "$ID.question",
            "Question",
            PromptRole.QUESTION,
            "chat-question.md",
            listOf(PromptVariable("question", "What the reader typed.")),
            "Asked about each occurrence.",
        )

    val PIPELINE =
        PromptPipeline(
            ID,
            "Construct ranking",
            GROUP,
            "Scores each occurrence for how likely the reader's yes-or-no question holds for it.",
            PromptApi.DECISIONS,
            listOf(STATE, QUESTION),
        ) { prompts ->
            ConstructRankingRequest(prompts, SAMPLE_QUESTION)
                .run { DecisionRequest(state, mapOf(rankQuestionId(0) to question(sampleCase()))) }
                .toPromptPreview()
        }

    private fun sampleCase() = buildRankCase(SAMPLE_FILE, SAMPLE_RANGE, SAMPLE_SOURCE.text)
}

/** Groups occurrences by the role they play. */
internal object ConstructTopicPrompts {
    private const val ID = "constructs.topics"

    val SYSTEM =
        PromptPart(
            "$ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "construct-topic-system.md",
            listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
        )

    val TOPICS =
        TopicPipeline(
            ID,
            "Construct topics",
            GROUP,
            "Sorts occurrences into topics by their role and what they act on, and gives a reason for each.",
            SYSTEM,
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
        ) {
            TopicSample(
                constructTopicEvidence(
                    constructSiteSources(
                        ConstructReport(listOf(SAMPLE_FILE), 1, 0),
                        mapOf(SAMPLE_SOURCE.path to SAMPLE_SOURCE),
                    ).single(),
                ),
            )
        }
}

private val SAMPLE_RANGE =
    ConstructRange(4, 6, ConstructKind.TRY_CATCH, "catch (IOException)", "catch (e: IOException) { retry(request) }")
private val SAMPLE_FILE = FileConstructs("src/Client.kt", "/project/src/Client.kt", listOf(SAMPLE_RANGE))
private val SAMPLE_SOURCE =
    CodeFile(
        SAMPLE_FILE.path,
        SAMPLE_FILE.absolutePath,
        """
        fun send(request: Request): Response =
            try {
                transport.execute(request)
            } catch (e: IOException) {
                retry(request)
            }
        """.trimIndent() + "\n",
    )
