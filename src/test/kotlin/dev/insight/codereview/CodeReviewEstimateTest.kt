package dev.insight.codereview

import dev.insight.agent.SourceSide
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummarizer
import dev.insight.review.ReviewSummaryOptions
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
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

    @Test fun `the estimate matches the requests of a full run`() =
        runBlockingWithTimeout {
            val tree = codeSummaryTree(snapshot.files)
            val evidence = CodeSummaryEvidence(snapshot)
            val options = CODE_SUMMARY_OPTIONS.copy(concurrency = 1)
            val estimate = estimateSummaryRequests(ReviewSummaries(tree), options, evidence)
            val model = SummaryModel()
            var saved = ReviewSummaries(tree)
            val run =
                ReviewSummarizer(model::complete, null, options, evidence).run(saved, "", {
                    saved.summarize(it).also { s ->
                        saved = s
                    }
                })
            Assert.assertTrue(run.summaries.complete)
            Assert.assertEquals(run.requests, estimate)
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
            val mixedEvidence = CodeSummaryEvidence(mixedSnap)
            val options =
                ReviewSummaryOptions(patchChars = 4_000, batchChars = 600, filesPerRequest = 2, foldersPerRequest = 2, concurrency = 1)

            // 1. Fresh run with mixed sizes and local empty files (empty/ reuses identical local summaries with 0 requests).
            val freshStart = ReviewSummaries(mixedTree)
            val freshEstimate = estimateSummaryRequests(freshStart, options, mixedEvidence)
            var freshSaved = freshStart
            val freshRun =
                ReviewSummarizer(SummaryModel()::complete, null, options, mixedEvidence)
                    .run(freshSaved, "", { freshSaved.summarize(it).also { s -> freshSaved = s } })
            Assert.assertTrue(freshRun.summaries.complete)
            Assert.assertEquals(freshRun.requests, freshEstimate)

            // 2. Folder containing only empty files requires zero requests.
            val onlyEmpty = codeSnapshot(codeFile("blank/A.kt", ""), codeFile("blank/B.kt", ""))
            val onlyEmptyTree = codeSummaryTree(onlyEmpty.files)
            val onlyEmptyEvidence = CodeSummaryEvidence(onlyEmpty)
            val onlyEmptyEstimate = estimateSummaryRequests(ReviewSummaries(onlyEmptyTree), options, onlyEmptyEvidence)
            var onlyEmptySaved = ReviewSummaries(onlyEmptyTree)
            val onlyEmptyRun =
                ReviewSummarizer(SummaryModel()::complete, null, options, onlyEmptyEvidence)
                    .run(onlyEmptySaved, "", { onlyEmptySaved.summarize(it).also { s -> onlyEmptySaved = s } })
            Assert.assertEquals(0, onlyEmptyRun.requests)
            Assert.assertEquals(onlyEmptyRun.requests, onlyEmptyEstimate)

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
            val retainedEstimate = estimateSummaryRequests(retainedStart, options, mixedEvidence)
            var retainedSaved = retainedStart
            val retainedRun =
                ReviewSummarizer(SummaryModel()::complete, null, options, mixedEvidence)
                    .run(retainedSaved, "", { retainedSaved.summarize(it).also { s -> retainedSaved = s } })
            Assert.assertTrue(retainedRun.summaries.complete)
            Assert.assertEquals(retainedRun.requests, retainedEstimate)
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
            val evidence = CodeSummaryEvidence(snapshot)
            val options = CODE_SUMMARY_OPTIONS.copy(concurrency = 1, foldersPerRequest = 4)

            val estimate = estimateSummaryRequests(cleared, options, evidence, restartComplete = false)
            val model = SummaryModel()
            val topicRequests = mutableListOf<List<com.google.gson.JsonObject>>()
            var nextId = 0
            val complete: dev.insight.llm.CompletionFn = { req ->
                val nodes = model.nodes(req)
                synchronized(topicRequests) { topicRequests += nodes }
                dev.insight.llm.Completion(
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
            var saved = cleared
            val run =
                ReviewSummarizer(complete, null, options, evidence)
                    .run(saved, "", { saved.summarize(it).also { s -> saved = s } })
            Assert.assertTrue(run.summaries.complete)
            Assert.assertEquals(run.requests, estimate)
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

    @Test fun `source blocks show a part or the head of a file within the limits`() {
        val part = big.chunks[1].lines
        Assert.assertEquals(
            ReviewSourceRange(big.path, part.first, minOf(part.last, part.first + 199), SourceSide.CURRENT),
            sourceBlockRange(big, part),
        )
        val head = sourceBlockRange(big, null)!!
        Assert.assertEquals(1, head.startLine)
        Assert.assertTrue(head.endLine <= 200 && big.lines(1..head.endLine).length <= CODE_SOURCE_CHARS)
        val wide = codeFile("src/Wide.kt", (1..200).joinToString("\n") { "x".repeat(300) })
        val cut = sourceBlockRange(wide, null)!!
        Assert.assertTrue(wide.lines(1..cut.endLine).length <= CODE_SOURCE_CHARS)
        Assert.assertTrue(wide.lines(1..cut.endLine + 1).length > CODE_SOURCE_CHARS)
        Assert.assertNull(sourceBlockRange(codeFile("src/Line.kt", "y".repeat(CODE_SOURCE_CHARS + 1)), null))
        Assert.assertNull(sourceBlockRange(codeFile("src/Empty.kt", ""), null))
    }

    @Test fun `status line counts files skipped files and parts and suggests a subdirectory when cut`() {
        val loaded =
            snapshot.copy(
                skipped = listOf(SkippedFile("src/a.png", SkipReason.BINARY), SkippedFile("src/z.kt", SkipReason.LIMIT)),
                truncated = true,
                overLimit = 1_200,
            )
        Assert.assertEquals(
            "32 files · 1,201 skipped · 1 large file split into ${big.chunks.size} parts · Stopped at the scope limit: " +
                "1,200 files not loaded. Choose a subdirectory.",
            codeStatusText(loaded),
        )
    }
}
