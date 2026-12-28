package dev.insight.codereview

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTool
import dev.insight.agent.asPromptTools
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.model.RadarSymbolKind
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptRole
import dev.insight.review.ReviewPrompts
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.SummaryPipeline
import dev.insight.review.SummaryPrompts
import dev.insight.review.SummarySample
import dev.insight.review.TopicPipeline
import dev.insight.review.TopicSample
import dev.insight.review.buildSummaryTree

/** The small files the previews of this package show. */
internal object CodeSamples {
    val client =
        CodeFile(
            "src/Client.kt",
            "/project/src/Client.kt",
            "fun send(request: Request) = retry { transport.execute(request) }\n\nfun <T> retry(block: () -> T): T = block()\n",
        )
    private val transport =
        CodeFile("src/Transport.kt", "/project/src/Transport.kt", "class Transport {\n    fun execute(request: Request) = Unit\n}\n")

    val snapshot = CodeSnapshot(CodeScope("src", "/project/src"), listOf(client, transport))

    val symbols =
        listOf("send" to 1, "retry" to 3).map { (name, line) ->
            DeepTopicSource(
                "${client.path}#$name:$line",
                client.path,
                client.absolutePath,
                name,
                RadarSymbolKind.FUNCTION,
                line..line,
                client.text,
                client.lines(line..line),
                symbolCounts = null,
                fingerprint = name,
            )
        }
}

/** The topic classifications of a code review and of Deep topics. */
internal object CodeTopicPrompts {
    val TOPICS =
        TopicPipeline(
            "code-review.topics",
            "Code topics",
            PromptGroups.CODE_REVIEW,
            "Gives every file in a review's scope a topic.",
            PromptPart(
                "code-review.topics.system",
                "Instructions",
                PromptRole.SYSTEM,
                "code-topic-system.md",
                listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
            ),
            listOf(CodeToolDefinitions.READ_CODE.asPromptTool()),
        ) {
            val evidence = codeTopicEvidence(CodeSamples.snapshot) { ReviewSummaries(buildSummaryTree(CodeSamples.snapshot.files)) }
            TopicSample(evidence(CodeSamples.client, ReviewTopics(CodeSamples.snapshot.files)))
        }

    val DEEP =
        TopicPipeline(
            "code-review.deep-topics",
            "Deep topics",
            PromptGroups.CODE_REVIEW,
            "Gives every class, function and other symbol in scope a topic.",
            PromptPart(
                "code-review.deep-topics.system",
                "Instructions",
                PromptRole.SYSTEM,
                "deep-topic-system.md",
                listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
            ),
            ProjectToolDefinitions.CONTEXT.asPromptTools(),
        ) { TopicSample(deepTopicEvidence(CodeSamples.symbols.first())) }
}

/** The summaries of a code review and of Deep topics, which share how they open and how they condense. */
internal object CodeSummaryPrompts {
    private const val ID = "code-review.summaries"
    private const val DEEP_ID = "code-review.deep-topic-summaries"

    val OPENING =
        PromptPart(
            "$ID.opening",
            "Role and answer format",
            PromptRole.SYSTEM,
            "code-summary-prefix.md",
            SummaryPrompts.OPENING_VARIABLES,
            "Opens every code summary request.",
        )
    val LEAF = PromptPart("$ID.leaf", "Files and parts", PromptRole.SYSTEM, "code-summary-leaf.md")
    val BRANCH =
        PromptPart(
            "$ID.branch",
            "Folders and topics",
            PromptRole.SYSTEM,
            "code-summary-branch.md",
            description = "For summaries written from the summaries beneath them.",
        )
    val SYMBOL = PromptPart("$DEEP_ID.leaf", "Symbols", PromptRole.SYSTEM, "deep-topic-summary-leaf.md")

    val SUMMARIES =
        SummaryPipeline(
            ID,
            "Code summaries",
            PromptGroups.CODE_REVIEW,
            "Summarizes the files and folders in a review's scope.",
            OPENING,
            LEAF,
            BRANCH,
        ) { SummarySample(CodeSamples.snapshot.files, CodeSummaryEvidence(CodeSamples.snapshot), CODE_SUMMARY_OPTIONS) }

    val DEEP =
        SummaryPipeline(
            DEEP_ID,
            "Deep topic summaries",
            PromptGroups.CODE_REVIEW,
            "Summarizes the topics of Deep topics and the symbols in them.",
            OPENING,
            SYMBOL,
            BRANCH,
            topicsOnly = true,
        ) { SummarySample(CodeSamples.symbols, DeepTopicSummaryEvidence("src"), DEEP_TOPIC_SUMMARY_OPTIONS) }
}
