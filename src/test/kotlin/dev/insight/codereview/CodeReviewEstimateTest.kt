package dev.insight.codereview

import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeSnapshot
import dev.insight.model.SummaryKind
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummarizer
import dev.insight.review.ReviewSummaryOptions
import dev.insight.review.ReviewSummaryRun
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.estimateSummaryRequests
import dev.insight.review.seedTopicSummaries
import dev.insight.review.summarize
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert
import org.junit.Test

class CodeReviewEstimateTest {
    private val big = codeFile("src/lib/Big.kt", largeSource(300))
    private val files =
        (1..30).map { codeFile("src/app/F$it.kt", "fun f$it() = $it\n") } +
            listOf(codeFile("docs/README.md", "# Steps\n"), big)
    private val snapshot = codeSnapshot(*files.toTypedArray())

    private suspend fun assertEstimateMatchesRun(
        case: String,
        start: ReviewSummaries,
        options: ReviewSummaryOptions,
        source: CodeSnapshot,
        restartComplete: Boolean = true,
        complete: CompletionFn = SummaryModel()::complete,
    ): ReviewSummaryRun {
        val evidence = CodeSummaryEvidence(source)
        val estimate = estimateSummaryRequests(start, options, evidence, restartComplete = restartComplete)
        var saved = start
        val run =
            ReviewSummarizer(complete, null, Prompts.BUNDLED, options, evidence)
                .run(saved, "", { saved.summarize(it).also { s -> saved = s } })
        Assert.assertEquals(case, run.requests, estimate)
        return run
    }

    @Test fun `the estimate matches fake completion runs for mixed sizes local empty files and retained entries`() =
        runBlockingWithTimeout {
            val mixed =
                listOf(
                    codeFile("empty/Blank1.kt", ""),
                    codeFile("empty/Blank2.kt", ""),
                    codeFile("mixed/Empty.kt", ""),
                    codeFile("mixed/Small.kt", "fun small() = 1\n"),
                    codeFile("mixed/Medium.kt", "fun medium() {\n" + "    val x = 1\n".repeat(30) + "}\n"),
                    codeFile("big/Large.kt", largeSource(120)),
                )
            val mixedSnap = codeSnapshot(*mixed.toTypedArray())
            val mixedTree = codeSummaryTree(mixedSnap.files)
            val options =
                ReviewSummaryOptions(patchChars = 4_000, batchChars = 600, filesPerRequest = 2, foldersPerRequest = 2, concurrency = 1)

            // 1. A full run with the default options over small files and a chunked one.
            val full = ReviewSummaries(codeSummaryTree(snapshot.files))
            val fullRun = assertEstimateMatchesRun("default options", full, CODE_SUMMARY_OPTIONS.copy(concurrency = 1), snapshot)
            Assert.assertTrue(fullRun.summaries.complete)

            // Fresh run with mixed sizes and local empty files (empty/ reuses identical local summaries with 0 requests).
            val freshStart = ReviewSummaries(mixedTree)
            val freshRun = assertEstimateMatchesRun("mixed sizes", freshStart, options, mixedSnap)
            Assert.assertTrue(freshRun.summaries.complete)

            // 2. Folder containing only empty files requires zero requests.
            val onlyEmpty = codeSnapshot(codeFile("blank/A.kt", ""), codeFile("blank/B.kt", ""))
            val onlyEmptyTree = codeSummaryTree(onlyEmpty.files)
            val onlyEmptyRun = assertEstimateMatchesRun("only empty files", ReviewSummaries(onlyEmptyTree), options, onlyEmpty)
            Assert.assertEquals(0, onlyEmptyRun.requests)

            // 3. Retained entries: pre-fill some leaves (including identical siblings) and verify estimate matches remaining requests.
            val blank1 = mixedTree.scopeNode("empty/Blank1.kt", SummaryKind.FILE)!!
            val blank2 = mixedTree.scopeNode("empty/Blank2.kt", SummaryKind.FILE)!!
            val smallLeaf = mixedTree.scopeNode("mixed/Small.kt", SummaryKind.FILE)!!
            val retainedStart =
                freshStart.summarize(
                    mapOf(
                        blank1.id to Summary.plain("Retained blank."),
                        blank2.id to Summary.plain("Retained blank."),
                        smallLeaf.id to Summary.plain("Retained small."),
                    ),
                )
            val retainedRun = assertEstimateMatchesRun("retained entries", retainedStart, options, mixedSnap)
            Assert.assertTrue(retainedRun.summaries.complete)
        }

    @Test fun `the estimate matches fake completion runs when topic branches and chunked files share a wave`() =
        runBlockingWithTimeout {
            val topics =
                ReviewTopics(files)
                    .assign(big.path, "Core > Big")
                    .let { initial ->
                        files.filter { it.path != big.path }.fold(initial) { acc, file -> acc.assign(file.path, "App > Files") }
                    }
            val topicTree = codeTopicSummaryTree(topics)
            val seeded = seedTopicSummaries(ReviewSummaries(topicTree), fillAll(ReviewSummaries(codeSummaryTree(snapshot.files))))
            // Clear Big.kt's file node and all topic branches so Big.kt (non-topic branch) and App>Files (topic branch) share a wave.
            val bigFileNode = topicTree.nodes.first { it.kind == SummaryKind.FILE && it.path == big.path }
            val cleared =
                seeded.without(
                    setOf(bigFileNode.id) +
                        topicTree.nodes
                            .filter { it.isTopicBranch }
                            .map { it.id }
                            .toSet(),
                )
            val options = CODE_SUMMARY_OPTIONS.copy(concurrency = 1, foldersPerRequest = 4)

            val model = SummaryModel()
            val topicRequests = mutableListOf<List<com.google.gson.JsonObject>>()
            var nextId = 0
            val complete: CompletionFn = { req ->
                val nodes = model.nodes(req)
                synchronized(topicRequests) { topicRequests += nodes }
                Completion(
                    dev.insight.review.reviewJson.toJson(
                        mapOf(
                            "summaries" to
                                nodes.map {
                                    val place = (it["location"] ?: it["topic_path"]).asString
                                    val seq = synchronized(topicRequests) { ++nextId }
                                    mapOf(
                                        "id" to it["id"].asInt,
                                        "segments" to
                                            listOf(
                                                mapOf(
                                                    "text" to "${it["kind"].asString} $place #$seq",
                                                    "from" to listOf(it["start_line"]?.asString ?: "1"),
                                                ),
                                            ),
                                    )
                                },
                        ),
                    ),
                )
            }
            val run = assertEstimateMatchesRun("topic branches", cleared, options, snapshot, restartComplete = false, complete)
            Assert.assertTrue(run.summaries.complete)
            // Big.kt (non-topic branch) and App > Files (topic branch) must not be pooled into the same request.
            Assert.assertTrue(
                topicRequests.none { batch ->
                    batch.any { it.has("location") } && batch.any { it.has("topic_path") }
                },
            )
        }

    @Test fun `the estimate counts only missing work and restarts complete trees`() {
        val tree = codeSummaryTree(snapshot.files)
        val evidence = CodeSummaryEvidence(snapshot)
        val full = estimateSummaryRequests(ReviewSummaries(tree), CODE_SUMMARY_OPTIONS, evidence)
        val complete = fillAll(ReviewSummaries(tree))
        Assert.assertEquals(full, estimateSummaryRequests(complete, CODE_SUMMARY_OPTIONS, evidence))
        Assert.assertEquals(0, estimateSummaryRequests(complete, CODE_SUMMARY_OPTIONS, evidence, restartComplete = false))
        // Only the root is missing with distinct child summaries: one branch request; identical children reuse locally (0).
        val rootless = ReviewSummaries(tree, tree.nodes.filter { it.id != tree.root.id }.associate { it.id to "${it.id}" })
        Assert.assertEquals(1, estimateSummaryRequests(rootless, CODE_SUMMARY_OPTIONS, evidence))
        val identicalRootless = ReviewSummaries(tree, tree.nodes.filter { it.id != tree.root.id }.associate { it.id to "x" })
        Assert.assertEquals(0, estimateSummaryRequests(identicalRootless, CODE_SUMMARY_OPTIONS, evidence))
        Assert.assertEquals(0, estimateSummaryRequests(ReviewSummaries(codeSummaryTree(emptyList())), CODE_SUMMARY_OPTIONS, evidence))
    }

    @Test fun `topic estimates count missing files or every file of a complete result`() {
        val topics = ReviewTopics(files)
        Assert.assertEquals(files.size, estimateTopicRequests(topics))
        val partial = topics.assign(files[0].path, "Code>Steps").assign(files[1].path, "Code>Steps")
        Assert.assertEquals(files.size - 2, estimateTopicRequests(partial))
        val complete = files.fold(topics) { acc, file -> acc.assign(file.path, "Code>Steps") }
        Assert.assertEquals(files.size, estimateTopicRequests(complete))
    }
}
