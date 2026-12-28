package dev.insight.codereview

import com.google.gson.JsonParser
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.model.RadarSymbolKind
import dev.insight.prompts.PipelineRun
import dev.insight.prompts.Prompts
import dev.insight.prompts.SentPrompts
import dev.insight.prompts.assertEditedTextsAreSent
import dev.insight.prompts.assertToolChoicesAreSent
import dev.insight.prompts.declaredTool
import dev.insight.prompts.editedPrompts
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.WallScope
import dev.insight.review.reviewJson
import dev.insight.review.wall.WALL_CANVAS_CHAT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/** Edits of this package's pipelines must reach the requests the production code sends, not only the previews. */
class CodePromptPipelinesTest {
    private val projectTools = ProjectToolDefinitions.CONTEXT.map(::declaredTool)
    private val a = codeFile("app/a.kt", "fun parse() = 1\n")
    private val b = codeFile("docs/b.kt", "fun help() = 2\n")
    private val big = codeFile("src/lib/Big.kt", largeSource())
    private val question = listOf(ChatMessage(ChatRole.USER, "Why?"))
    private val symbols =
        listOf(deepTopicSymbol("load", 1), deepTopicSymbol("save", 2), deepTopicSymbol("render", 3))
    private val reference = CodeMatchReference("fun again() {}", "again", "B.kt", RadarSymbolKind.FUNCTION, 1..1)
    private val source = "fun retry() {\n    again()\n}\n"
    private val heatFile = heatFiles(listOf(deepTopicAtom("retry", 1..3, source = source))).single()

    private fun deepTopicSymbol(
        name: String,
        line: Int,
    ) = DeepTopicSource(
        "A.kt#$name:$line",
        "A.kt",
        "/root/A.kt",
        name,
        RadarSymbolKind.FUNCTION,
        line..line,
        "fun load() = 1\nfun save() = 2\nfun render() = 3",
        "fun $name() = $line",
        symbolCounts = null,
        fingerprint = name,
    )

    private fun state() = CodeReviewState().apply { update(codeSnapshot(a, b, big)) }

    private suspend fun ChatBackend.ask() {
        reply(question) {}
    }

    private fun chats(
        prompts: Prompts,
        sent: SentPrompts,
        state: CodeReviewState,
    ) = CodeReviewChats(
        state,
        completion = { sent.completion { "ok" } },
        captureContext = { FakeCodeReviewContext(state) },
        reviewTools = { codeReviewTools(it) + projectTools },
        wallTools = { codeWallChatTools(it) + projectTools },
        focus = { ChatFocus("app/a.kt", listOf(a.path)) },
        selectedPaths = { emptyList() },
        readAddedFile = { null },
        budget = { ChatBudget.of(it) },
        ui = EmptyCoroutineContext,
        prompts = { prompts },
    )

    private fun runner(
        state: CodeReviewState,
        complete: CompletionFn,
        prompts: Prompts,
    ) = CodePipelineRunner(
        state,
        completion = { complete },
        object : CodePipelineHost {
            override fun captureContext() = FakeCodeReviewContext(state)

            override suspend fun confirm(
                requests: Int,
                what: String,
            ) = true

            override fun pipelineStarted() = Unit

            override fun pipelineEnded() = Unit
        },
        summaryContextChars = { 64_000 },
        topicContextChars = { { 48_000 } },
        ui = EmptyCoroutineContext,
        prompts = { prompts },
    )

    /** Answers a summary request, whatever surrounds its evidence. */
    private fun summaryAnswer(request: CompletionRequest): String {
        val content = request.messages.last { it.role == LlmRole.USER }.content
        val input = JsonParser.parseString(content.substring(content.indexOf('{'), content.lastIndexOf('}') + 1)).asJsonObject
        val answers =
            input["nodes"].asJsonArray.map { it.asJsonObject }.map { node ->
                val from = if (node.has("children")) "C1" else node["start_line"]?.asString ?: "1"
                mapOf("id" to node["id"].asInt, "segments" to listOf(mapOf("text" to "Does ${node["id"]}.", "from" to listOf(from))))
            }
        return reviewJson.toJson(mapOf("summaries" to answers))
    }

    private suspend fun summaries(
        prompts: Prompts,
        sent: SentPrompts,
    ) {
        val state = state()
        val complete = sent.completion(answer = ::summaryAnswer)
        runner(state, complete, prompts).run(ReviewPipeline.SUMMARIES)
        val context = FakeCodeReviewContext(state)
        context.startTopics()
        for (file in listOf(a, b, big)) context.assignTopic(file.path, if (file == big) "Net > Retry" else "Storage > Loading")
        runner(state, complete, prompts).run(ReviewPipeline.TOPIC_SUMMARIES)
        assertTrue(state.topicSummaries.complete)
        // A run started from a search adds its query.
        val snapshot = codeSnapshot(a, b)
        var saved = ReviewSummaries(codeSummaryTree(snapshot.files))
        codeSummarizer(complete, CodeSummaryEvidence(snapshot), prompts, 64_000)
            .run(saved, "", { saved.summarize(it).also { next -> saved = next } }, queryContext = "retries")
    }

    private suspend fun topics(
        prompts: Prompts,
        sent: SentPrompts,
    ) {
        runner(state(), sent.completion { """{"topic":"Storage > Loading"}""" }, prompts).run(ReviewPipeline.TOPICS)
    }

    private suspend fun deepTopics(
        prompts: Prompts,
        sent: SentPrompts,
    ) {
        var topics = ReviewTopics(symbols)
        deepTopicGenerator(sent.completion { """{"topic":"Core > Lines"}""" }, projectTools, prompts)
            .run(topics, "", { path, label -> topics.assign(path, label).also { topics = it } })
    }

    private suspend fun deepSummaries(
        prompts: Prompts,
        sent: SentPrompts,
    ) {
        val topics = ReviewTopics(symbols, symbols.associate { it.path to "Core > Lines" })
        var saved = deepTopicSummariesFor(topics, null)
        val run =
            summarizeDeepTopics(
                sent.completion(answer = ::summaryAnswer),
                saved,
                DeepTopicSummaryEvidence("src"),
                prompts,
                save = { entries -> saved.summarize(entries).also { saved = it } },
            )
        assertTrue(run.error, run.summaries.complete)
    }

    private fun heatChat(
        chat: HeatChatPipeline,
        reference: CodeMatchReference?,
    ) = PipelineRun(chat.pipeline) { prompts, sent ->
        val target = HeatChatTarget(heatFile.blocks.first(), heatFile, "retries", 0.7, null, 0.5, reference = reference)
        codeHeatmapChatBackend(target, sent.completion { "ok" }, projectTools, prompts).ask()
    }

    private val cases =
        listOf(
            PipelineRun(CodeChatPrompts.REVIEW) { prompts, sent -> chats(prompts, sent, state()).review.ask() },
            PipelineRun(CodeChatPrompts.WALL_FILE) { prompts, sent -> chats(prompts, sent, state()).wall(a.path).ask() },
            PipelineRun(CodeChatPrompts.WALL) { prompts, sent ->
                val state = state()
                state.pages.showWall(WallScope(listOf(b.path), "docs"))
                chats(prompts, sent, state).wall(WALL_CANVAS_CHAT).ask()
            },
            PipelineRun(CodeTopicPrompts.TOPICS.pipeline, ::topics),
            PipelineRun(CodeSummaryPrompts.SUMMARIES.pipeline, ::summaries),
            PipelineRun(CodeTopicPrompts.DEEP.pipeline, ::deepTopics),
            PipelineRun(CodeSummaryPrompts.DEEP.pipeline, ::deepSummaries),
            heatChat(HeatChatPipeline.HEATMAP, null),
            heatChat(HeatChatPipeline.MATCH, reference),
            PipelineRun(CodeMatchPrompts.PIPELINE) { prompts, sent ->
                codeMatchAsk(reference, "", prompts).rank(sent.decisions, heatFile.blocks) {}
            },
            PipelineRun(CodeHeatmapPrompts.PIPELINE) { prompts, sent ->
                heatmapAsk("retries", prompts)!!.rank(sent.decisions, heatFile.blocks) {}
            },
        )

    @Test fun `every pipeline of the package is covered here or with the shared review pages`() {
        val shared = setOf(CodePagePrompts.ATOMS_CHAT.pipeline.id, CodePagePrompts.CHART_SEARCH.pipeline.id)
        assertEquals(
            CodePromptContributor().pipelines().map { it.id }.toSet() - shared,
            cases.map { it.pipeline.id }.toSet(),
        )
    }

    @Test fun `every edited text reaches the request, in its role`() = assertEditedTextsAreSent(cases)

    @Test fun `the declared tools are those offered, and tool edits reach the request`() = assertToolChoicesAreSent(cases)

    @Test fun `editing a Code match text scores the blocks anew`() {
        val edited = editedPrompts(CodeMatchPrompts.QUESTION, "Does it match?")
        assertNotEquals(codeMatchAsk(reference, "retry", Prompts.BUNDLED).key, codeMatchAsk(reference, "retry", edited).key)
        assertEquals("${reference.id}\u0000retry", codeMatchAsk(reference, "retry", Prompts.BUNDLED).key)
    }
}
