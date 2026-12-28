package dev.insight.diff

import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.decisions.DecisionBackend
import dev.insight.decisions.DecisionLimits
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.diff.walk.WalkChatPrompts
import dev.insight.diff.walk.WalkLink
import dev.insight.diff.walk.WalkLinkPrompts
import dev.insight.diff.walk.WalkLinkVerifier
import dev.insight.diff.walk.WalkOptions
import dev.insight.diff.walk.WalkRelation
import dev.insight.diff.walk.WalkResearchPrompts
import dev.insight.diff.walk.WalkScope
import dev.insight.diff.walk.WalkToolNames
import dev.insight.diff.walk.WalkTriage
import dev.insight.diff.walk.WalkTriagePrompts
import dev.insight.diff.walk.WalkthroughPrompts
import dev.insight.diff.walk.WalkthroughWorkflow
import dev.insight.diff.walk.toolCall
import dev.insight.diff.walk.walkHunks
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.prompts.PipelineRun
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.Prompts
import dev.insight.prompts.SentPrompts
import dev.insight.prompts.assertEditedTextsAreSent
import dev.insight.prompts.assertToolChoicesAreSent
import dev.insight.prompts.declaredTool
import dev.insight.prompts.editedPrompts
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryOptions
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.reviewJson
import dev.insight.review.summarize
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The user's edits must reach the requests of the diff review; `ReviewPromptPipelinesTest` covers its Atoms and Charts pages. */
class DiffPromptPipelinesTest {
    private val files = RenameFixture.files
    private val hunks = walkHunks(files)
    private val root = "src/User.kt#1"
    private val projectTools = ProjectToolDefinitions.CONTEXT.map(::declaredTool)
    private val question = listOf(ChatMessage(ChatRole.USER, "Why?"))

    private class Context : DiffReviewContext {
        override suspend fun state(
            offset: Int,
            patchBudget: Int,
        ) = "state"

        override suspend fun read(
            paths: List<String>,
            offset: Int,
        ) = "patch"

        override suspend fun addNotes(notes: List<ReviewNote>) = "added"
    }

    private fun backends(
        prompts: () -> Prompts,
        complete: CompletionFn,
    ) = DiffChatBackends(
        DiffReviewState().apply { update(ReviewSnapshot(files, emptyList())) },
        captureContext = { Context() },
        focus = { ChatFocus("User.kt", listOf("src/User.kt")) },
        selectedPaths = { emptyList() },
        walkCanvas = { WalkCanvasView(listOf(root), emptyList()) },
        completion = { complete },
        prompts = prompts,
        reviewTools = { diffChatTools(it) + projectTools },
        projectTools = { projectTools },
        addedFileText = { "class Extra" },
        budgetOf = { ChatBudget.of(it) },
        ui = Dispatchers.Unconfined,
    )

    private fun chat(
        pipeline: PromptPipeline,
        backend: DiffChatBackends.() -> ChatBackend,
    ) = PipelineRun(pipeline) { prompts, sent -> backends({ prompts }, sent.completion { "ok" }).backend().reply(question) }

    private suspend fun classify(generator: ReviewTopicGenerator) {
        var topics = ReviewTopics(files)
        generator.run(topics, "", { path, topic -> topics.assign(path, topic).also { topics = it } })
    }

    private val readFiles = declaredTool(DiffToolDefinitions.READ_FILES)

    /** Summarizes folders and topics whose files are partly too long, started from a search query. */
    private suspend fun summarize(
        prompts: Prompts,
        sent: SentPrompts,
    ) {
        var answers = 0
        val complete =
            sent.completion { request ->
                val user = request.messages[1].content
                val ids =
                    Regex("\"required_output_ids\":\\[([\\d,]+)]")
                        .find(user)
                        ?.groupValues
                        ?.get(1)
                        ?.split(',') ?: listOf("1")
                val from =
                    if ("\"children\"" in user) {
                        "C1"
                    } else {
                        Regex("[\"n](\\d+)\\|[+-]").find(user)?.groupValues?.get(1) ?: "1"
                    }
                reviewJson.toJson(
                    mapOf(
                        "summaries" to
                            ids.map {
                                val segment = mapOf("text" to "Does ${++answers}.", "from" to listOf(from))
                                mapOf("id" to it.toInt(), "segments" to listOf(segment))
                            },
                    ),
                )
            }
        val changed = SAMPLE_CHANGE
        val topics = ReviewTopics(changed, changed.associate { it.path to "Core > Files" })
        for (tree in listOf(buildSummaryTree(changed), buildTopicSummaryTree(topics))) {
            for (patchChars in listOf(60, 6_000)) {
                var saved = ReviewSummaries(tree)
                diffSummarizer(complete, readFiles, prompts, ReviewSummaryOptions(patchChars = patchChars, attempts = 1))
                    .run(saved, "", { saved.summarize(it).also { next -> saved = next } }, queryContext = "retries")
            }
        }
    }

    private fun isTurn(request: CompletionRequest) = request.tools.any { it.name == WalkToolNames.RECORD_STEP }

    /** Walks the whole change and then one pick of it, recording the requests of the turns or those of their [research]. */
    private fun walk(research: Boolean): suspend (Prompts, SentPrompts) -> Unit =
        { prompts, sent ->
            val complete =
                sent.replying(counts = { isTurn(it) != research }) { request ->
                    val step = request.messages.count { it.role == LlmRole.TOOL }
                    when {
                        !isTurn(request) -> Completion("Found nothing.")
                        step == 1 -> toolCall("ask_subagent", """{"task":"Who calls it?","hunk_ids":["$root"],"paths":["src/A.kt"]}""")
                        step == 2 -> {
                            val recorded = """{"title":"Rename","explanation":"x","root":"$root","hunks":["src/A.kt#1"]}"""
                            toolCall("record_step", recorded)
                        }
                        else -> Completion("Done.")
                    }
                }
            for (scope in listOf(null, WalkScope("Function fetchUser", listOf(root)))) {
                WalkthroughWorkflow(complete, null, prompts, projectTools, WalkOptions(maxSeedTurns = 3)).run(files, "", scope = scope)
            }
        }

    private val runs =
        listOf(
            chat(DiffChatPrompts.REVIEW) { review() },
            chat(DiffChatPrompts.WALL_FILE) { wall("src/User.kt") },
            chat(DiffChatPrompts.WALL_CANVAS) { wall(WALL_CANVAS_CHAT) },
            chat(WalkChatPrompts.CARD) { walk(root) },
            chat(WalkChatPrompts.CANVAS) { walk(WALL_CANVAS_CHAT) },
            PipelineRun(DiffTopicPrompts.TOPICS.pipeline) { prompts, sent ->
                classify(diffTopicGenerator(sent.completion { """{"topic":"A>B"}""" }, readFiles, prompts, patchChars = 20))
            },
            PipelineRun(DiffTopicPrompts.GROUPING.pipeline) { prompts, sent ->
                classify(diffGroupingGenerator(sent.completion { """{"topic":"A>B"}""" }, readFiles, prompts, patchChars = 20))
            },
            PipelineRun(DiffSummaryPrompts.SUMMARIES.pipeline, ::summarize),
            PipelineRun(CodeMovePrompts.PIPELINE) { prompts, sent ->
                val (source, target) = SAMPLE_CHANGE
                CodeMoveVerifier(sent.decisions, DecisionLimits.of(DecisionBackend.SYSTEM_ONE), prompts)
                    .verify(source, target, listOf(MovedBlock(source.path, target.path, 1..1, 8..8, 1)))
            },
            PipelineRun(WalkTriagePrompts.PIPELINE) { prompts, sent -> WalkTriage(sent.decisions, prompts).classify(hunks) },
            PipelineRun(WalkLinkPrompts.PIPELINE) { prompts, sent ->
                val links = WalkRelation.entries.map { WalkLink(root, "src/A.kt#1", it, "calls it") }
                WalkLinkVerifier(sent.decisions, prompts).verify(links, hunks.associateBy { it.id })
            },
            PipelineRun(WalkthroughPrompts.PIPELINE, walk(research = false)),
            PipelineRun(WalkResearchPrompts.PIPELINE, walk(research = true)),
        )

    @Test fun `every pipeline of the diff review is covered`() {
        val elsewhere = setOf(DiffPagePrompts.ATOMS_CHAT.pipeline.id, DiffPagePrompts.CHART_SEARCH.pipeline.id)
        assertEquals(DiffPromptContributor().pipelines().map { it.id }.toSet() - elsewhere, runs.map { it.pipeline.id }.toSet())
    }

    @Test fun `every edited text reaches the request, in its role`() = assertEditedTextsAreSent(runs)

    @Test fun `the declared tools are those offered, and tool edits reach the request`() = assertToolChoicesAreSent(runs)

    @Test fun `a file added to the wall is discussed with the edited prompts`() {
        val sent = SentPrompts()
        val edits = editedPrompts(DiffChatPrompts.WALL_FILE_SYSTEM, "EDITED").customization
        val prompts = Prompts(edits.withToolEnabled(DiffChatPrompts.WALL_FILE, DiffChatPrompts.WALL_FILE.tools.first(), false))
        runBlockingWithTimeout { backends({ prompts }, sent.completion { "ok" }).wall("src/Extra.kt").reply(question) }
        val system = sent.texts.first().second
        assertTrue(system.startsWith("EDITED\n\n") && "class Extra" in system)
        assertFalse("point_to_code" in sent.tools)
    }

    @Test fun `a walkthrough keeps its recording tools`() {
        val pipeline = WalkthroughPrompts.PIPELINE
        val required = pipeline.tools.filter { it.required }
        assertEquals(WalkToolNames.RECORDING, required.mapTo(HashSet()) { it.name })
        val optional = pipeline.tools.filterNot { it.required }
        val edits = optional.fold(PromptCustomization.EMPTY) { edits, tool -> edits.withToolEnabled(pipeline, tool, false) }
        val sent = runs.single { it.pipeline === pipeline }.send(Prompts(edits))
        assertEquals(WalkToolNames.RECORDING, sent.tools.keys)
    }

    @Test fun `an edit applies from the next chat turn on`() {
        var prompts = Prompts.BUNDLED
        val sent = SentPrompts()
        val chat = backends({ prompts }, sent.completion { "ok" }).review()
        runBlockingWithTimeout { chat.reply(question) }
        assertTrue(sent.texts.none { "EDITED" in it.second })
        prompts = editedPrompts(DiffChatPrompts.REVIEW_SYSTEM, "EDITED")
        runBlockingWithTimeout { chat.reply(question) }
        assertTrue(sent.texts.any { "EDITED" in it.second })
    }
}
