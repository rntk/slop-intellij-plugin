package dev.insight.review

import com.google.gson.JsonObject
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.codereview.CodeHeatmapPrompts
import dev.insight.codereview.CodePagePrompts
import dev.insight.codereview.CodePromptContributor
import dev.insight.codereview.CodeReviewContext
import dev.insight.codereview.codeReviewTools
import dev.insight.codereview.codeWallChatTools
import dev.insight.diff.DiffPagePrompts
import dev.insight.diff.DiffPromptContributor
import dev.insight.diff.DiffReviewContext
import dev.insight.diff.DiffSummaryEvidence
import dev.insight.diff.diffReviewTools
import dev.insight.diff.wallChatTools
import dev.insight.graph.RelationKind
import dev.insight.llm.LlmTool
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.prompts.PipelineRun
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptRole
import dev.insight.prompts.Prompts
import dev.insight.prompts.SentPrompts
import dev.insight.prompts.assertEditedTextsAreSent
import dev.insight.prompts.assertToolChoicesAreSent
import dev.insight.prompts.declaredTool
import dev.insight.prompts.editedPrompts
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomChatPipeline
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomMergeOptions
import dev.insight.review.atoms.AtomMergePipeline
import dev.insight.review.atoms.AtomMerger
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomSummarizer
import dev.insight.review.atoms.AtomSummaryPipeline
import dev.insight.review.atoms.AtomTopicPrompts
import dev.insight.review.atoms.AtomTopicWorkflow
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.ReviewDialect
import dev.insight.review.atoms.atomChatBackend
import dev.insight.review.atoms.diffAtoms
import dev.insight.review.constructs.ConstructAnswerPrompts
import dev.insight.review.constructs.ConstructBatchChatRunner
import dev.insight.review.constructs.ConstructChatPrompts
import dev.insight.review.constructs.ConstructChatScope
import dev.insight.review.constructs.ConstructChatTarget
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructRanker
import dev.insight.review.constructs.ConstructRankingPrompts
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructTopicPrompts
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.review.constructs.buildRankCase
import dev.insight.review.constructs.constructChatBackend
import dev.insight.review.constructs.constructSiteSources
import dev.insight.review.constructs.constructTopicGenerator
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** Edits must reach the requests the production code sends, not only the previews that `PromptPipelineContractTest` checks. */
class ReviewPromptPipelinesTest {
    private inline fun <reified T> unused(): T =
        Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ -> error("${method.name} is not used") } as T

    private val projectTools = ProjectToolDefinitions.CONTEXT.map(::declaredTool)
    private val codeContext = unused<CodeReviewContext>()
    private val diffContext = unused<DiffReviewContext>()
    private val question = listOf(ChatMessage(ChatRole.USER, "Why?"))

    private val code = CodeFile("src/A.kt", "/p/src/A.kt", "fun a() = 1\n\nfun b() = 2\n")
    private val diff = reviewFile("src/A.kt")
    private val codeAtoms =
        listOf("a" to 1, "b" to 3).map { (name, line) ->
            ReviewAtom("src/A.kt#$name:$line", code.path, AtomKind.DECLARATION, name, line..line, code.lines(line..line))
        }

    private fun reviewFile(path: String) =
        ReviewFile(path, "/p/$path", null, "modified", "@@ -1,2 +1,2 @@ a\n-old\n+new\n same\n@@ -9,2 +9,2 @@ b\n-x\n+y\n z\n", "f:$path")

    private fun atoms(dialect: ReviewDialect) = if (dialect == ReviewDialect.DIFF) diffAtoms(listOf(diff)) else codeAtoms

    private fun source(dialect: ReviewDialect): ReviewSource = if (dialect == ReviewDialect.DIFF) diff else code

    private val range = ConstructRange(1, 1, ConstructKind.RETURN, "return", "return 1")
    private val constructs = FileConstructs(code.path, code.absolutePath, listOf(range))

    private fun atomCases(dialect: ReviewDialect) =
        listOf(
            PipelineRun(AtomSummaryPipeline.of(dialect).pipeline) { prompts, sent ->
                val answer = if (dialect == ReviewDialect.DIFF) "Changes it." else """{"u1":[{"text":"Does it.","from":1,"to":1}]}"""
                AtomSummarizer(sent.completion { answer }, prompts).summarize(listOf(AtomUnit.of(atoms(dialect).take(1)))) {}
            },
            PipelineRun(AtomMergePipeline.of(dialect).pipeline) { prompts, sent ->
                AtomMerger(sent.decisions, prompts, AtomMergeOptions(tinyWeight = 0)).merge(atoms(dialect))
            },
        )

    private fun atomChat(
        chat: AtomChatPipeline,
        tools: List<ChatTool>,
    ) = PipelineRun(chat.pipeline) { prompts, sent ->
        val source = source(chat.dialect)
        val focus = AtomChatFocus.Block(AtomUnit.of(atoms(chat.dialect).take(1)), null)
        atomChatBackend(focus, chat, mapOf(source.path to source), "src", sent.completion { "ok" }, tools, prompts).reply(question)
    }

    private fun chartSearch(
        search: ChartSearchPipeline,
        tools: List<ChatTool>,
    ) = PipelineRun(
        search.pipeline,
    ) { prompts, sent -> ChartPathSearch(sent.completion { """{"paths":[]}""" }, tools, search, prompts).find("retry") }

    private val link =
        TreeConnectionSite(1, 1, listOf(TreeConnectionOccurrence(RelationKind.CALL, 1, 1, CodeSnippet(1, 1, listOf("b()")), null)))

    private fun briefer(
        prompts: Prompts,
        sent: SentPrompts,
    ) = TreeBriefer(sent.completion { "calls it" }, projectTools.filter { it.definition.name == "read_file" }, prompts)

    private val cases =
        ReviewDialect.entries.flatMap(::atomCases) +
            listOf(
                PipelineRun(AtomTopicPrompts.TOPICS.pipeline) { prompts, sent ->
                    AtomTopicWorkflow(sent.completion { """{"topic":"A>B"}""" }, prompts)
                        .run(listOf(code), AtomSummaries(listOf(AtomUnit.of(codeAtoms.take(1)))), emptyMap(), emptyMap(), { _, _ -> })
                },
                atomChat(CodePagePrompts.ATOMS_CHAT, codeWallChatTools(codeContext) + projectTools),
                atomChat(DiffPagePrompts.ATOMS_CHAT, wallChatTools(diffContext) + projectTools),
                chartSearch(
                    CodePagePrompts.CHART_SEARCH,
                    codeReviewTools(codeContext).filter { it.definition.name in setOf("list_code_files", "read_code", "search_code") },
                ),
                chartSearch(
                    DiffPagePrompts.CHART_SEARCH,
                    diffReviewTools(diffContext).filter { it.definition.name in setOf("get_current_diff", "read_diff_files") },
                ),
                PipelineRun(TreeBriefPrompts.LINK_PIPELINE) { prompts, sent -> briefer(prompts, sent).link("A.kt", "B.kt", link) },
                PipelineRun(TreeBriefPrompts.OCCURRENCE_PIPELINE) { prompts, sent ->
                    briefer(prompts, sent).occurrence("A.kt", "B.kt", link, 0)
                },
                PipelineRun(ConstructChatPrompts.PIPELINE) { prompts, sent ->
                    val target = ConstructChatTarget(ConstructChatScope.File(constructs), code, isDiff = false)
                    constructChatBackend(target, sent.completion { "ok" }, projectTools, prompts).reply(question)
                },
                PipelineRun(ConstructAnswerPrompts.PIPELINE) { prompts, sent ->
                    ConstructBatchChatRunner(sent.completion { "ok" }, prompts, projectTools)
                        .run("Why?", listOf(buildBatchChatCase(constructs, range, code, isDiff = false))) {}
                },
                PipelineRun(ConstructRankingPrompts.PIPELINE) { prompts, sent ->
                    ConstructRanker(sent.decisions, prompts)
                        .rank("Is it safe?", listOf(buildRankCase(constructs, range, code.text))) {}
                },
                PipelineRun(ConstructTopicPrompts.TOPICS.pipeline) { prompts, sent ->
                    var topics = ReviewTopics(constructSiteSources(ConstructReport(listOf(constructs), 1, 0), mapOf(code.path to code)))
                    constructTopicGenerator(sent.completion { """{"topic":"A>B"}""" }, projectTools, prompts)
                        .run(topics, "", { path, topic -> topics.assign(path, topic).also { topics = it } })
                },
                PipelineRun(SampleSummaries.SUMMARIES.pipeline, ::summarize),
            )

    /** A pipeline declared the way the diff, code and Deep topics summaries are meant to be. */
    private object SampleSummaries {
        private const val ID = "test.summaries"

        val READ = LlmTool("read_more", "Reads on.", JsonObject().apply { addProperty("type", "object") })
        val SUMMARIES =
            SummaryPipeline(
                ID,
                "Sample summaries",
                PromptGroups.DIFF_REVIEW,
                "Summarizes the samples.",
                opening =
                    PromptPart("$ID.opening", "Role", PromptRole.SYSTEM, "diff-summary-prefix.md", SummaryPrompts.OPENING_VARIABLES),
                leaf = PromptPart("$ID.files", "Files", PromptRole.SYSTEM, "diff-summary-leaf.md"),
                branch = PromptPart("$ID.folders", "Folders", PromptRole.SYSTEM, "diff-summary-branch.md"),
                readTool = READ,
            ) { SummarySample(listOf("A.kt", "B.kt").map { ReviewFile(it, "/p/$it", null, "modified", "-a\n+b\n", it) }, SampleEvidence()) }
    }

    private class SampleEvidence(
        private val texts: SummaryEvidence = DiffSummaryEvidence(),
    ) : SummaryEvidence by texts {
        override val pipeline get() = SampleSummaries.SUMMARIES

        /** Cut evidence then goes through the read tool. */
        override fun pages(
            node: SummaryNode,
            limit: Int,
        ): List<SummaryEvidencePage>? = null

        override fun leafSystem(
            prompts: Prompts,
            tree: ReviewSummaryTree,
            focus: String,
        ) = pipeline.leafSystem(prompts, "\n\nScope: src", focus)

        override fun branchSystem(
            prompts: Prompts,
            focus: String,
        ) = pipeline.branchSystem(prompts, focus = focus)
    }

    /** Summarizes a folder tree and a topic tree whose files are partly too long, started from a search query. */
    private suspend fun summarize(
        prompts: Prompts,
        sent: SentPrompts,
    ) {
        val files = listOf("src/A.kt", "src/B.kt").map(::reviewFile)
        val topics = ReviewTopics(files, files.associate { it.path to "Core > Files" })
        var answers = 0
        val complete =
            sent.completion { request ->
                val ids = Regex("\"required_output_ids\":\\[([\\d,]+)]").find(request.messages[1].content)!!.groupValues[1].split(',')
                val branch = "\"children\"" in request.messages[1].content
                reviewJson.toJson(
                    mapOf(
                        "summaries" to
                            ids.map {
                                val from = listOf(if (branch) "C1" else "2")
                                mapOf("id" to it.toInt(), "segments" to listOf(mapOf("text" to "Does ${++answers}.", "from" to from)))
                            },
                    ),
                )
            }
        for (tree in listOf(buildSummaryTree(files), buildTopicSummaryTree(topics))) {
            for (patchChars in listOf(10, 6_000)) {
                var saved = ReviewSummaries(tree)
                val options = ReviewSummaryOptions(patchChars = patchChars, attempts = 1)
                val run =
                    ReviewSummarizer(complete, declaredTool(SampleSummaries.READ), prompts, options, SampleEvidence())
                        .run(saved, "", { saved.summarize(it).also { next -> saved = next } }, queryContext = "retries")
                assertTrue(run.error, run.summaries.complete)
            }
        }
    }

    @Test fun `every pipeline of the shared review pages is covered here`() {
        val registered =
            (ReviewPromptContributor().pipelines() + DiffPromptContributor().pipelines() + CodePromptContributor().pipelines())
                .map { it.id }
                .filter { it.startsWith("review.") || it.startsWith("constructs.") || ".atoms." in it || it.endsWith(".chart-search") }
        assertEquals(registered.toSet(), cases.map { it.pipeline.id }.filterNot { it.startsWith("test.") }.toSet())
        assertFalse(CodeHeatmapPrompts.PIPELINE.id in registered)
    }

    @Test fun `every edited text reaches the request, in its role`() = assertEditedTextsAreSent(cases)

    @Test fun `the declared tools are those offered, and tool edits reach the request`() = assertToolChoicesAreSent(cases)

    @Test fun `a summary pipeline previews every part it sends`() {
        val pipeline = SampleSummaries.SUMMARIES.pipeline
        assertEquals(
            listOf(
                "System (file)",
                "User (file)",
                "User (long file)",
                "System (folder)",
                "User (folder)",
                "System (topic)",
                "User (topic)",
            ),
            pipeline.preview(Prompts.BUNDLED).blocks.map { it.label },
        )
        for (part in pipeline.parts) {
            part.checkDefault()
            assertTrue(part.id, pipeline.preview(editedPrompts(part, "MARKER")).blocks.any { "MARKER" in it.text })
        }
    }

    @Test fun `a topic tree pipeline has neither folders nor queries`() {
        val parts =
            listOf("prefix", "leaf", "branch").map {
                PromptPart(
                    "test.deep.$it",
                    it,
                    PromptRole.SYSTEM,
                    "code-summary-$it.md",
                    if (it ==
                        "prefix"
                    ) {
                        SummaryPrompts.OPENING_VARIABLES
                    } else {
                        emptyList()
                    },
                )
            }
        val pipeline =
            SummaryPipeline("test.deep", "Deep", "Tests", "", parts[0], parts[1], parts[2], topicsOnly = true) {
                SummarySample(listOf(reviewFile("A.kt"), reviewFile("B.kt")), SampleEvidence())
            }.pipeline
        assertFalse(SummaryPrompts.QUERY in pipeline.parts)
        assertFalse(SummaryPrompts.JSON_ONLY in pipeline.parts)
        assertEquals(
            listOf(
                "System (file)",
                "User (file)",
                "System (topic)",
                "User (topic)",
            ),
            pipeline.preview(Prompts.BUNDLED).blocks.map {
                it.label
            },
        )
    }

    @Test fun `user data is inserted literally`() {
        val target = ConstructChatTarget(ConstructChatScope.File(constructs), code, isDiff = false)
        val sent = SentPrompts()
        runBlockingWithTimeout {
            constructChatBackend(target, sent.completion { "ok" }, projectTools, editedPrompts(ConstructChatPrompts.QUESTION, "Briefly:"))
                .reply(listOf(ChatMessage(ChatRole.USER, "What is {{question}}?")))
        }
        assertEquals("Briefly: What is {{question}}?", sent.texts.last().second)
    }
}
