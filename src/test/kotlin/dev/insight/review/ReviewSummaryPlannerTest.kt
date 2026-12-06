package dev.insight.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewSummaryPlannerTest {
    private class Source(
        override val path: String,
        override val fingerprint: String = path,
        override val facts: List<String> = emptyList(),
    ) : ReviewSource {
        override val absolutePath = "/project/$path"
    }

    @Test fun `planLeafBatches preserves order enforces limits and puts cut leaves at the end`() {
        val tree =
            buildSummaryTree(
                listOf(Source("a.kt"), Source("big.kt"), Source("b.kt"), Source("c.kt"), Source("d.kt")),
            )
        val leaves = tree.nodes.filter { it.children.isEmpty() }
        val sizes = mapOf("a.kt" to 40, "big.kt" to 120, "b.kt" to 50, "c.kt" to 45, "d.kt" to 20)
        val options = ReviewSummaryOptions(patchChars = 100, batchChars = 80, filesPerRequest = 2)

        val batches = planLeafBatches(leaves, options) { sizes.getValue(it.path) }

        assertEquals(
            listOf(listOf("a.kt"), listOf("b.kt"), listOf("c.kt", "d.kt"), listOf("big.kt")),
            batches.map { batch -> batch.map { it.path } },
        )
    }

    @Test fun `planSummaryWaveBatches batches leaves regular branches and topic branches separately`() {
        val leaves =
            listOf(
                SummaryNode(0, SummaryKind.FILE, "a.kt", "a.kt", null, emptyList(), listOf("a.kt"), "k0", "file:a.kt"),
                SummaryNode(1, SummaryKind.FILE, "b.kt", "b.kt", null, emptyList(), listOf("b.kt"), "k1", "file:b.kt"),
            )
        val regularBranches =
            listOf(
                SummaryNode(2, SummaryKind.FILE, "big.kt", "big.kt", null, listOf(10, 11), listOf("big.kt"), "k2", "file:big.kt"),
                SummaryNode(3, SummaryKind.GROUP, "src", "1-2", null, listOf(12, 13), listOf("x.kt", "y.kt"), "k3", "group:src"),
                SummaryNode(4, SummaryKind.DIRECTORY, "src", "src", null, listOf(14, 15), listOf("x.kt", "y.kt"), "k4", "dir:src"),
            )
        val topicBranches =
            listOf(
                SummaryNode(
                    5,
                    SummaryKind.DIRECTORY,
                    "Auth",
                    "Auth",
                    null,
                    listOf(16, 17),
                    listOf("a.kt", "b.kt"),
                    "k5",
                    "topic:Auth",
                    isTopicBranch = true,
                ),
                SummaryNode(
                    6,
                    SummaryKind.DIRECTORY,
                    "Billing",
                    "Billing",
                    null,
                    listOf(18, 19),
                    listOf("c.kt", "d.kt"),
                    "k6",
                    "topic:Billing",
                    isTopicBranch = true,
                ),
                SummaryNode(
                    7,
                    SummaryKind.ROOT,
                    "",
                    "Topics",
                    null,
                    listOf(5, 6),
                    listOf("a.kt", "b.kt", "c.kt", "d.kt"),
                    "k7",
                    "topic:",
                    isTopicBranch = true,
                ),
            )
        val options = ReviewSummaryOptions(patchChars = 100, batchChars = 500, filesPerRequest = 8, foldersPerRequest = 2)

        val batches = planSummaryWaveBatches(leaves + regularBranches + topicBranches, options) { 10 }

        assertEquals(
            listOf(
                SummaryBatchKind.LEAF to listOf(0, 1),
                SummaryBatchKind.BRANCH to listOf(2, 3),
                SummaryBatchKind.BRANCH to listOf(4),
                SummaryBatchKind.TOPIC_BRANCH to listOf(5, 6),
                SummaryBatchKind.TOPIC_BRANCH to listOf(7),
            ),
            batches.map { it.kind to it.nodes.map(SummaryNode::id) },
        )
    }

    @Test fun `planLocalSummaries resolves local leaves single children and identical siblings`() {
        val tree = buildSummaryTree(listOf(Source("empty.kt"), Source("src/only.kt"), Source("dup/a.kt"), Source("dup/b.kt")))
        val emptyLeaf = tree.scopeNode("empty.kt", SummaryKind.FILE)!!
        val onlyLeaf = tree.scopeNode("src/only.kt", SummaryKind.FILE)!!
        val onlyDir = tree.scopeNode("src", SummaryKind.DIRECTORY)!!
        val dupA = tree.scopeNode("dup/a.kt", SummaryKind.FILE)!!
        val dupB = tree.scopeNode("dup/b.kt", SummaryKind.FILE)!!
        val dupDir = tree.scopeNode("dup", SummaryKind.DIRECTORY)!!

        val localLeaves =
            planLocalSummaries(
                ReviewSummaries(tree),
                listOf(emptyLeaf.id, onlyLeaf.id),
                localSummary = { node -> if (node.path == "empty.kt") Summary.plain("Empty.") else null },
            )
        assertEquals(mapOf(emptyLeaf.id to Summary.plain("Empty.")), localLeaves)

        val withSameChildren =
            ReviewSummaries(tree).summarize(
                mapOf(
                    onlyLeaf.id to Summary.plain("Only."),
                    dupA.id to Summary.plain("Identical."),
                    dupB.id to Summary.plain("Identical."),
                ),
                reuseSingleChildren = false,
            )
        val reused = planLocalSummaries(withSameChildren, listOf(onlyDir.id, dupDir.id), { null }, reuseSingleChildren = true)
        assertEquals(setOf(onlyDir.id, dupDir.id), reused.keys)
        assertEquals("Only.", reused.getValue(onlyDir.id).text)
        assertEquals("Identical.", reused.getValue(dupDir.id).text)

        val disabled = planLocalSummaries(withSameChildren, listOf(onlyDir.id, dupDir.id), { null }, reuseSingleChildren = false)
        assertTrue(disabled.isEmpty())
    }

    @Test fun `estimateSummaryRequests respects nodeIds restartComplete reuseSingleChildren and unique modeled siblings`() {
        val tree = buildSummaryTree(listOf(Source("src/a.kt"), Source("src/b.kt"), Source("docs/readme.md")))
        val options = ReviewSummaryOptions(patchChars = 100, batchChars = 1_000, filesPerRequest = 8, foldersPerRequest = 4)
        val empty = ReviewSummaries(tree)
        val a = tree.scopeNode("src/a.kt", SummaryKind.FILE)!!
        val b = tree.scopeNode("src/b.kt", SummaryKind.FILE)!!
        val src = tree.scopeNode("src", SummaryKind.DIRECTORY)!!

        // Wave 1: 3 leaves in 1 batch. Wave 2: src (2 children) and docs (single child -> reused!). Wave 3: root -> 1 batch.
        assertEquals(3, estimateSummaryRequests(empty, options, { 10 }))
        // Disabling single-child reuse requires an extra request for docs in wave 2 (batched with src).
        assertEquals(3, estimateSummaryRequests(empty, options, { 10 }, reuseSingleChildren = false))
        val singleChildTree = buildSummaryTree(listOf(Source("only/one.kt")))
        assertEquals(1, estimateSummaryRequests(ReviewSummaries(singleChildTree), options, { 10 }, reuseSingleChildren = true))
        assertEquals(3, estimateSummaryRequests(ReviewSummaries(singleChildTree), options, { 10 }, reuseSingleChildren = false))

        // Limiting to src and its children skips docs and root: wave 1 (a, b) + wave 2 (src) = 2 requests.
        assertEquals(2, estimateSummaryRequests(empty, options, { 10 }, nodeIds = setOf(a.id, b.id, src.id)))

        // Complete tree restarts when restartComplete = true, returns 0 when false.
        var all = empty
        while (true) {
            val ready = all.ready()
            if (ready.isEmpty()) break
            all = all.summarize(ready.associateWith { Summary.plain("Summary $it") })
        }
        assertEquals(3, estimateSummaryRequests(all, options, { 10 }, restartComplete = true))
        assertEquals(0, estimateSummaryRequests(all, options, { 10 }, restartComplete = false))
    }
}
