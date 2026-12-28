package dev.insight.review.atoms

import dev.insight.agent.PROJECT_CONTEXT
import dev.insight.chat.ChatPrompts
import dev.insight.chat.chatMessages
import dev.insight.chat.question
import dev.insight.decisions.toPromptPreview
import dev.insight.llm.toPromptPreview
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptTool
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewPrompts
import dev.insight.review.Summary
import dev.insight.review.TopicPipeline
import dev.insight.review.TopicSample
import dev.insight.review.reviewInput
import dev.insight.review.reviewText

private const val DIFF_ID = "diff-review.atoms"
private const val CODE_ID = "code-review.atoms"

/** The summaries of the Atoms page: one hunk or declaration, or a few merged ones, at a time. */
internal class AtomSummaryPipeline private constructor(
    dialect: ReviewDialect,
    id: String,
    group: String,
    description: String,
    resource: String,
) {
    private val system =
        PromptPart("$id.system", "Instructions", PromptRole.SYSTEM, resource, listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE))
    private val input = ReviewPrompts.inputPart(id, "The code or diff to summarize, with its file and name.")

    val pipeline =
        PromptPipeline(id, "Atom summaries", group, description, PromptApi.LLM, listOf(system, input)) { prompts ->
            atomSummaryMessages(listOf(AtomUnit.of(listOf(sampleAtoms(dialect).first()))), prompts).toPromptPreview()
        }

    fun system(prompts: Prompts): String = prompts.reviewText(system)

    fun input(prompts: Prompts): (String) -> String = prompts.reviewInput(input)

    companion object {
        private val DIFF =
            AtomSummaryPipeline(
                ReviewDialect.DIFF,
                "$DIFF_ID.summary",
                PromptGroups.DIFF_REVIEW,
                "Summarizes each diff hunk, or a few related ones together, on the Atoms page.",
                "atom-summary-diff-system.md",
            )
        private val CODE =
            AtomSummaryPipeline(
                ReviewDialect.CODE,
                "$CODE_ID.summary",
                PromptGroups.CODE_REVIEW,
                "Summarizes each declaration, or a few related ones together, on the Atoms page.",
                "atom-summary-code-system.md",
            )

        fun of(dialect: ReviewDialect): AtomSummaryPipeline =
            when (dialect) {
                ReviewDialect.DIFF -> DIFF
                ReviewDialect.CODE -> CODE
            }
    }
}

/** The Decisions question whether two neighbouring atoms share one summary. */
internal class AtomMergePipeline private constructor(
    dialect: ReviewDialect,
    id: String,
    group: String,
    description: String,
    resource: String,
) {
    private val question =
        PromptPart(
            "$id.question",
            "Question",
            PromptRole.QUESTION,
            resource,
            listOf(PromptVariable("ref", "Names the pair the question is about.")),
            "Asked about each pair of neighbours.",
        )

    val pipeline =
        PromptPipeline(id, "Atom merging", group, description, PromptApi.DECISIONS, listOf(question)) { prompts ->
            val (first, second) = sampleAtoms(dialect)
            atomMergeRequest(listOf(MergeCandidate(listOf(first), listOf(second))), prompts).toPromptPreview()
        }

    fun question(
        prompts: Prompts,
        ref: String,
    ): String = prompts.render(question, mapOf("ref" to ref))

    companion object {
        private val DIFF =
            AtomMergePipeline(
                ReviewDialect.DIFF,
                "$DIFF_ID.merge",
                PromptGroups.DIFF_REVIEW,
                "Decides which neighbouring diff hunks belong together and get one summary on the Atoms page.",
                "atoms/diff-merge-question.md",
            )
        private val CODE =
            AtomMergePipeline(
                ReviewDialect.CODE,
                "$CODE_ID.merge",
                PromptGroups.CODE_REVIEW,
                "Decides which neighbouring declarations belong together and get one summary on the Atoms page.",
                "atoms/code-merge-question.md",
            )

        fun of(dialect: ReviewDialect): AtomMergePipeline =
            when (dialect) {
                ReviewDialect.DIFF -> DIFF
                ReviewDialect.CODE -> CODE
            }
    }
}

/** Topics of atoms, for code and diff reviews alike. */
internal object AtomTopicPrompts {
    private const val ID = "review.atoms.topics"

    val SYSTEM =
        PromptPart(
            "$ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "atom-topic-system.md",
            listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
        )

    val TOPICS =
        TopicPipeline(
            ID,
            "Atom topics",
            ReviewPrompts.SHARED_GROUP,
            "Sorts the hunks or declarations of the Atoms page into topics.",
            SYSTEM,
        ) {
            TopicSample(
                atomTopicEvidence(
                    SAMPLE_CODE.path,
                    AtomUnit.of(listOf(sampleAtoms(ReviewDialect.CODE).first())),
                    summary = "Sends a request and retries it when it fails.",
                    fileTopic = "Networking > Requests",
                ),
            )
        }
}

/** The texts of the Atoms page's chats, which [AtomChatPipeline] declares for each kind of review. */
internal object AtomChatPrompts {
    val SYSTEM =
        PromptPart(
            "review.atoms.chat.system",
            "Role",
            PromptRole.SYSTEM,
            "atoms-chat-system.md",
            description = "Opens the system prompt. The part of the review asked about follows at the end.",
        )
    val CODE_RULES =
        PromptPart("$CODE_ID.chat.rules", "Tools and answer style", PromptRole.SYSTEM, "atoms-chat-code-policy.md")

    /** The parts that make up the fixed text of the system prompt, in order. */
    fun systemParts(dialect: ReviewDialect): List<PromptPart> =
        when (dialect) {
            ReviewDialect.DIFF -> listOf(SYSTEM, ReviewPrompts.DIFF_CHAT_RULES)
            ReviewDialect.CODE -> listOf(SYSTEM, CODE_RULES, PROJECT_CONTEXT)
        }
}

/**
 * The chat of the Atoms page in reviews of one [dialect]. The review declares and registers it, as it knows the [tools]
 * its chat offers, and hands it to the Atoms page.
 */
internal class AtomChatPipeline(
    val dialect: ReviewDialect,
    tools: List<PromptTool>,
) {
    private val id = if (dialect == ReviewDialect.DIFF) "$DIFF_ID.chat" else "$CODE_ID.chat"
    val question = ChatPrompts.questionPart(id)

    val pipeline =
        PromptPipeline(
            id,
            "Atoms chat",
            if (dialect == ReviewDialect.DIFF) PromptGroups.DIFF_REVIEW else PromptGroups.CODE_REVIEW,
            "Answers questions about a sentence, atom, file or topic of the Atoms page.",
            PromptApi.LLM,
            AtomChatPrompts.systemParts(dialect) + question,
            tools,
        ) { prompts ->
            val unit = AtomUnit.of(listOf(sampleAtoms(dialect).first()))
            val focus = AtomChatFocus.Block(unit, Summary.plain("Retries failed requests."))
            val source: ReviewSource = if (dialect == ReviewDialect.DIFF) SAMPLE_DIFF else SAMPLE_CODE
            chatMessages(
                atomChatPrompt(focus, dialect, mapOf(source.path to source), "src", prompts),
                prompts.question(question)("Can this retry forever?"),
            ).toPromptPreview()
        }
}

private val SAMPLE_CODE =
    CodeFile(
        "src/Client.kt",
        "/project/src/Client.kt",
        "fun send(request: Request) = retry { transport.execute(request) }\n\nfun <T> retry(block: () -> T): T = block()\n",
    )

private val SAMPLE_DIFF =
    ReviewFile(
        SAMPLE_CODE.path,
        SAMPLE_CODE.absolutePath,
        null,
        "modified",
        "@@ -1,2 +1,2 @@ class Client\n-fun send(request: Request) = transport.execute(request)\n" +
            "+fun send(request: Request) = retry { transport.execute(request) }\n \n" +
            "@@ -9,1 +9,2 @@ class Client\n fun close() = transport.close()\n+fun <T> retry(block: () -> T): T = block()\n",
        "sample",
    )

private fun sampleAtoms(dialect: ReviewDialect): List<ReviewAtom> =
    when (dialect) {
        ReviewDialect.DIFF -> diffAtoms(listOf(SAMPLE_DIFF))
        ReviewDialect.CODE ->
            listOf("send" to 1, "retry" to 3).map { (name, line) ->
                val rows = line..line
                ReviewAtom("src/Client.kt#$name:$line", SAMPLE_CODE.path, AtomKind.DECLARATION, name, rows, SAMPLE_CODE.lines(rows))
            }
    }
