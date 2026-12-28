package dev.insight.diff.walk

import dev.insight.agent.ChatTool
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.agent.objectTool
import dev.insight.chat.ChatPrompts
import dev.insight.chat.chatMessages
import dev.insight.chat.question
import dev.insight.decisions.toPromptPreview
import dev.insight.diff.SAMPLE_CHANGE
import dev.insight.diff.SAMPLE_COMPARISON
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmTool
import dev.insight.llm.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.review.ReviewPrompts
import dev.insight.review.combinedPreview

private const val ID = "diff-review.walk"

/** The turns that build a walkthrough, each about a few changes. */
internal object WalkthroughPrompts {
    val SYSTEM =
        PromptPart(
            "$ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "diff-walkthrough-system.md",
            listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
        )
    val TURN =
        PromptPart(
            "$ID.turn",
            "Turn",
            PromptRole.USER,
            "walk/turn.md",
            listOf(
                PromptVariable("context", "What is compared and the reader's focus, when there are any."),
                PromptVariable("scope", "The text about a limited walkthrough; empty when it covers the whole change."),
                PromptVariable("status", "The progress and the steps so far.", required = false),
                PromptVariable("seed", "The changes to look at in this turn, with their code."),
                PromptVariable("task", "One of the two task texts."),
            ),
            "Starts each turn of the assistant.",
        )
    val SCOPE =
        PromptPart(
            "$ID.scope",
            "Limited walkthrough",
            PromptRole.USER,
            "walk/scope.md",
            listOf(
                PromptVariable("pick", "What the reader picked, with its changes and lines."),
                PromptVariable("hops", "How many links away from the pick to look.", required = false),
            ),
            "Added when the walkthrough starts from picked code.",
        )
    val TASK_NEW =
        PromptPart(
            "$ID.task-new",
            "Task for new changes",
            PromptRole.USER,
            "walk/task-new.md",
            listOf(PromptVariable("changes", "\"this change\" or \"these changes\".", required = false)),
        )
    val TASK_LINKED =
        PromptPart(
            "$ID.task-linked",
            "Task for changes already in steps",
            PromptRole.USER,
            "walk/task-linked.md",
            description = "Used in limited walkthroughs, to find what else the changes connect to.",
        )
    val REMINDER =
        PromptPart(
            "$ID.reminder",
            "Reminder",
            PromptRole.USER,
            "walk/reminder.md",
            listOf(PromptVariable("hunks", "The changes still to handle.")),
            "Sent when the assistant stops before every change of the turn is handled.",
        )

    /** Without its recording tools a run has no result. */
    val PIPELINE =
        PromptPipeline(
            ID,
            "Walkthrough",
            PromptGroups.DIFF_REVIEW,
            "Links the changes into steps that show what caused each change and what it leads to.",
            PromptApi.LLM,
            listOf(SYSTEM, TURN, SCOPE, TASK_NEW, TASK_LINKED, REMINDER),
            walkRunTools(NO_CHANGES, declaredTool(AskSubagentTool.DEFINITION), ProjectToolDefinitions.CONTEXT.map(::declaredTool))
                .all
                .map { it.definition }
                .asPromptTools(required = WalkToolNames.RECORDING),
        ) { prompts ->
            fun turn(
                walk: Walkthrough,
                scope: WalkScope?,
            ): List<LlmMessage> {
                val ledger = WalkLedger.of(walk)
                val tools = WalkTools(SAMPLE_CHANGE, ledger)
                return walkTurnMessages(prompts, listOf(SAMPLE_HUNK), scope, ledger, tools, SAMPLE_COMPARISON, "API changes", WalkOptions())
            }
            val pick = WalkScope("Function send", listOf(SAMPLE_HUNK), path = SAMPLE_CHANGE.first().path, lines = 1..1)
            combinedPreview(
                "new changes" to turn(Walkthrough.pending(SAMPLE_WALK.hunks), null).toPromptPreview(),
                "limited to a pick" to turn(SAMPLE_WALK, pick).drop(1).toPromptPreview(),
                "reminder" to listOf(LlmMessage.user(walkReminder(prompts, listOf(SAMPLE_HUNK)))).toPromptPreview(),
            )
        }
}

/** The helper that the walkthrough's ask_subagent starts. */
internal object WalkResearchPrompts {
    private const val RESEARCH_ID = "$ID.research"

    val SYSTEM =
        PromptPart(
            "$RESEARCH_ID.system",
            "Instructions",
            PromptRole.SYSTEM,
            "diff-walkthrough-subagent.md",
            listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE),
        )
    val TASK =
        PromptPart(
            "$RESEARCH_ID.task",
            "Task",
            PromptRole.USER,
            "walk/research-task.md",
            listOf(
                PromptVariable("task", "The question, as the assistant wrote it."),
                PromptVariable("evidence", "The files and changes to start from, when the assistant named any."),
            ),
        )

    val PIPELINE =
        PromptPipeline(
            RESEARCH_ID,
            "Walkthrough research",
            PromptGroups.DIFF_REVIEW,
            "Researches one question for the walkthrough and reports back briefly.",
            PromptApi.LLM,
            listOf(SYSTEM, TASK),
            (NO_CHANGES.readOnly().map { it.definition } + ProjectToolDefinitions.CONTEXT).asPromptTools(),
        ) { prompts ->
            val rows = WalkTools(SAMPLE_CHANGE, WalkLedger.of(SAMPLE_WALK)).renderHunks(listOf(SAMPLE_HUNK))
            walkResearchMessages(prompts, "Which changes call send?", listOf(SAMPLE_CHANGE.last().path), rows).toPromptPreview()
        }
}

/** The Decisions request that classifies changes, so that a walkthrough starts from the likely causes. */
internal object WalkTriagePrompts {
    private const val TRIAGE_ID = "$ID.triage"
    private val REF = PromptVariable("ref", "Names the change the question is about.")

    val KIND =
        PromptPart(
            "$TRIAGE_ID.kind",
            "Kind of change",
            PromptRole.QUESTION,
            "walk/kind-question.md",
            listOf(REF),
            "Asked about each change; the answers to choose from follow.",
        )
    val ROOT =
        PromptPart(
            "$TRIAGE_ID.root",
            "Likely cause",
            PromptRole.QUESTION,
            "walk/root-question.md",
            listOf(REF),
            "Asked about each change. Likely causes are walked first.",
        )

    /** The answers to [KIND]. */
    val KINDS: Map<HunkKind, PromptPart> =
        HunkKind.entries.associateWith { kind ->
            val name = kind.wire.replace('_', '-')
            PromptPart("$TRIAGE_ID.kind.$name", "Kind: ${kindTitle(kind)}", PromptRole.CRITERION, "walk/kind-$name.md")
        }

    val PIPELINE =
        PromptPipeline(
            TRIAGE_ID,
            "Walkthrough order",
            PromptGroups.DIFF_REVIEW,
            "Classifies the changes to decide which ones a walkthrough looks at first.",
            PromptApi.DECISIONS,
            listOf(KIND) + KINDS.values + ROOT,
        ) { prompts -> walkTriageRequest(SAMPLE_WALK.hunks.take(1), prompts, patchChars = 1_200).toPromptPreview() }

    private fun kindTitle(kind: HunkKind) =
        when (kind) {
            HunkKind.API_OR_SIGNATURE_CHANGE -> "API or signature"
            HunkKind.LOGIC -> "logic"
            HunkKind.NEW_CODE -> "new code"
            HunkKind.REMOVAL -> "removal"
            HunkKind.DOCS_OR_CONFIG -> "docs or configuration"
            HunkKind.TESTS -> "tests"
            HunkKind.RENAME_OR_MECHANICAL -> "rename or repeated edit"
            HunkKind.FORMATTING_OR_IMPORTS -> "formatting or imports"
        }
}

/** The Decisions check of the links a walkthrough recorded. */
internal object WalkLinkPrompts {
    private const val LINKS_ID = "$ID.links"

    val QUESTION =
        PromptPart(
            "$LINKS_ID.question",
            "Question",
            PromptRole.QUESTION,
            "walk/link-question.md",
            listOf(
                PromptVariable("ref", "Names the link the question is about."),
                PromptVariable("claim", "What a link of this type says."),
            ),
            "Asked about each link.",
        )

    /** What a link of each relation claims, inserted in [QUESTION]. */
    val CLAIMS: Map<WalkRelation, PromptPart> =
        WalkRelation.entries.associateWith { relation ->
            val name = relation.wire.replace('_', '-')
            PromptPart("$LINKS_ID.$name", "Claim: ${claimTitle(relation)}", PromptRole.QUESTION, "walk/link-$name.md")
        }

    val PIPELINE =
        PromptPipeline(
            LINKS_ID,
            "Walkthrough link check",
            PromptGroups.DIFF_REVIEW,
            "Checks whether the links of a walkthrough hold. Doubtful links are marked as weak.",
            PromptApi.DECISIONS,
            listOf(QUESTION) + CLAIMS.values,
        ) { prompts ->
            val (from, to) = SAMPLE_WALK.hunks
            val links = WalkRelation.entries.map { WalkLink(from.id, to.id, it, "passes the new argument") }
            walkLinksRequest(links, SAMPLE_WALK.hunks.associateBy { it.id }, prompts, patchChars = 1_000).toPromptPreview()
        }

    private fun claimTitle(relation: WalkRelation) =
        when (relation) {
            WalkRelation.CAUSES -> "one change caused the other"
            WalkRelation.SAME_EDIT -> "both are the same edit"
            WalkRelation.TESTS -> "one tests the other"
            WalkRelation.DOCUMENTS -> "one documents the other"
            WalkRelation.RELATED -> "both belong together"
        }
}

/** The chats beside a walkthrough: about one change's card, and about everything on the canvas. */
internal object WalkChatPrompts {
    private const val CARD_ID = "$ID.card-chat"
    private const val CANVAS_ID = "$ID.canvas-chat"

    val RULES =
        PromptPart(
            "$ID.chat-rules",
            "Tools and answer style",
            PromptRole.SYSTEM,
            "diff-walk-chat-policy.md",
            description = "Shared by the chats of a walkthrough.",
        )
    val CARD_SYSTEM =
        PromptPart(
            "$CARD_ID.system",
            "Role",
            PromptRole.SYSTEM,
            "diff-walk-card-chat-system.md",
            description = "Opens the system prompt. The change, its steps and its links follow at the end.",
        )
    val CARD_QUESTION = ChatPrompts.questionPart(CARD_ID)
    val CANVAS_SYSTEM =
        PromptPart(
            "$CANVAS_ID.system",
            "Role",
            PromptRole.SYSTEM,
            "diff-walk-canvas-chat-system.md",
            description = "Opens the system prompt. The steps and the cards on the canvas follow at the end.",
        )
    val CANVAS_QUESTION = ChatPrompts.questionPart(CANVAS_ID)

    private val TOOLS =
        walkChatTools(emptyList(), Walkthrough(emptyList()), ProjectToolDefinitions.CONTEXT.map(::declaredTool))
            .all
            .map { it.definition }
            .asPromptTools()

    val CARD =
        PromptPipeline(
            CARD_ID,
            "Walkthrough card chat",
            PromptGroups.DIFF_REVIEW,
            "Answers questions about one change of a walkthrough, beside its card.",
            PromptApi.LLM,
            listOf(CARD_SYSTEM, RULES, CARD_QUESTION),
            TOOLS,
        ) { prompts ->
            chatMessages(
                checkNotNull(walkCardChatPrompt(SAMPLE_WALK, SAMPLE_HUNK, SAMPLE_COMPARISON, prompts)),
                prompts.question(CARD_QUESTION)("Is every caller updated?"),
            ).toPromptPreview()
        }

    val CANVAS =
        PromptPipeline(
            CANVAS_ID,
            "Walkthrough canvas chat",
            PromptGroups.DIFF_REVIEW,
            "Answers questions about all the changes on a walkthrough's canvas.",
            PromptApi.LLM,
            listOf(CANVAS_SYSTEM, RULES, CANVAS_QUESTION),
            TOOLS,
        ) { prompts ->
            val view = WalkCanvasView(SAMPLE_WALK.hunks.map { it.id }, SAMPLE_WALK.steps.map { it.id }, focused = SAMPLE_HUNK)
            chatMessages(
                walkCanvasChatPrompt(SAMPLE_WALK, view, SAMPLE_COMPARISON, prompts),
                prompts.question(CANVAS_QUESTION)("Is every caller updated?"),
            ).toPromptPreview()
        }
}

/** Computed on use: the pipelines read the samples below while they are created. */
internal val WALK_PIPELINES get() =
    listOf(
        WalkTriagePrompts.PIPELINE,
        WalkthroughPrompts.PIPELINE,
        WalkResearchPrompts.PIPELINE,
        WalkLinkPrompts.PIPELINE,
        WalkChatPrompts.CARD,
        WalkChatPrompts.CANVAS,
    )

/** The walkthrough of [SAMPLE_CHANGE] that previews show: one step, from the changed function to its caller. */
private val SAMPLE_WALK: Walkthrough =
    walkHunks(SAMPLE_CHANGE).let { hunks ->
        val (root, caller) = hunks
        Walkthrough(
            hunks,
            listOf(WalkStep("S1", "Retry failed requests", "`send` now retries.", root.id, hunks.map { it.id })),
            listOf(WalkLink(root.id, caller.id, WalkRelation.CAUSES, "passes the new argument")),
            hunks.associate { it.id to HunkStatus.LINKED },
        )
    }

private val SAMPLE_HUNK = SAMPLE_WALK.hunks.first().id

/** Walkthrough tools to read the definitions from. */
private val NO_CHANGES = WalkTools(emptyList(), WalkLedger(emptyList()))

private fun declaredTool(definition: LlmTool): ChatTool = objectTool(definition) { error("Declares the tool only") }
