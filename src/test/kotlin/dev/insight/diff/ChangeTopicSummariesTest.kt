package dev.insight.diff

import com.google.gson.JsonParser
import dev.insight.llm.Completion
import dev.insight.review.ContextSummaryRequest
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryOptions
import dev.insight.review.ReviewSummaryTarget
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.SummaryKind
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.fillSummaryRequest
import dev.insight.review.resummaryRequest
import dev.insight.review.seedTopicSummaries
import dev.insight.review.summarize
import dev.insight.review.summarizeGrouping
import dev.insight.review.summarizeTopics
import dev.insight.review.topicReadingSummaries
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangeTopicSummariesTest {
    private fun file(
        path: String,
        version: String = "1",
    ) = ReviewFile(path, "/repo/$path", null, "modified", "-old\n+new", version)

    @Test fun `every topic prefix survives grouping and tree remains bounded and preorder`() {
        val files = (1..70).map { file("F$it.kt") }
        val topics = ReviewTopics(files, files.associate { it.path to "Storage > Wallet" })
        val tree = buildTopicSummaryTree(topics)
        assertEquals(
            setOf("topic:storage", "topic:storage > wallet"),
            tree.nodes
                .filter { it.kind == SummaryKind.DIRECTORY }
                .map { it.identity }
                .toSet(),
        )
        assertEquals(files.size, tree.nodes.count { it.kind == SummaryKind.FILE })
        tree.nodes.forEach { node ->
            assertTrue(node.children.size <= ReviewSummaryTree.MAX_CHILDREN)
            node.parent?.let {
                assertTrue(it < node.id)
                assertTrue(node.id in tree[it].children)
            }
        }
    }

    @Test fun `fills missing topics resumes without requests and shares file summaries`() =
        runBlockingWithTimeout {
            val state = DiffReviewState()
            state.update(ReviewSnapshot(listOf(file("a.kt"), file("b.kt"), file("c.kt")), emptyList()))
            state.assignTopic(state.revision, "a.kt", "Storage > Wallet")
            state.assignTopic(state.revision, "b.kt", "Storage > Wallet")
            state.assignTopic(state.revision, "c.kt", "UI > Checkout")
            val existingFile =
                state.summaries.tree.nodes
                    .single { it.path == "a.kt" && it.kind == SummaryKind.FILE }
            state.summarize(state.revision, mapOf(existingFile.id to "Existing summary"))
            var requests = 0
            var topicRequests = 0
            var fileRequests = 0
            val summarizer =
                diffSummarizer({ request ->
                    requests++
                    val nodes = JsonParser.parseString(request.messages.last().content).asJsonObject.getAsJsonArray("nodes")
                    val system = request.messages.first().content
                    if (nodes.all { it.asJsonObject["kind"].asString == "file" }) {
                        fileRequests++
                        assertFalse(system.contains("topic", ignoreCase = true))
                        assertTrue(nodes.all { !it.asJsonObject.has("topic_path") })
                    } else {
                        topicRequests++
                        assertTrue(system.contains("Topic labels provide context, not additional evidence."))
                        nodes.map { it.asJsonObject }.filter { it["kind"].asString == "topic" }.forEach {
                            assertEquals("Storage > Wallet", it["topic_path"].asString)
                            assertFalse(it.has("location"))
                        }
                        nodes.map { it.asJsonObject }.filter { it["kind"].asString == "root" }.forEach {
                            assertTrue(
                                it["children"].asJsonArray.all { child ->
                                    child.asJsonObject["kind"].asString == "topic" && child.asJsonObject.has("topic_path")
                                },
                            )
                        }
                    }
                    val answers =
                        nodes.map { node ->
                            "{\"id\":${node.asJsonObject.get("id")},\"segments\":[{\"text\":\"Generated summary\",\"from\":[\"1\"]}]}"
                        }
                    Completion("{\"summaries\":[${answers.joinToString()}]}")
                }, null)
            val run = summarizer.run(state.startTopicSummaries(state.revision), "", { state.summarizeTopics(state.revision, it) })
            assertTrue(run.summaries.complete)
            assertTrue(fileRequests > 0)
            assertTrue(topicRequests > 0)
            assertEquals("Existing summary", state.summaries.text(existingFile.id))
            assertTrue(
                state.summaries.tree.nodes
                    .filter { it.kind == SummaryKind.FILE }
                    .all { state.summaries.text(it.id) != null },
            )
            val before = requests
            summarizer.run(state.startTopicSummaries(state.revision), "", { state.summarizeTopics(state.revision, it) })
            assertEquals(before, requests)
        }

    @Test fun `one topic fills and resummarizes without the rest of the hierarchy`() =
        runBlockingWithTimeout {
            val state = DiffReviewState()
            state.update(ReviewSnapshot(listOf(file("a.kt"), file("b.kt"), file("c.kt"), file("d.kt")), emptyList()))
            state.assignTopic(state.revision, "a.kt", "Storage > Wallet")
            state.assignTopic(state.revision, "b.kt", "Storage > Wallet")
            state.assignTopic(state.revision, "c.kt", "Storage > Ledger")
            state.assignTopic(state.revision, "d.kt", "UI > Checkout")
            val sharedA =
                state.summaries.tree.nodes
                    .single { it.path == "a.kt" && it.kind == SummaryKind.FILE }
            state.summarize(state.revision, mapOf(sharedA.id to "Existing summary"))
            val tree = state.topicSummaries.tree

            fun node(identity: String) = tree.nodes.single { it.identity == identity }
            val storage = node("topic:storage")
            val wallet = node("topic:storage > wallet")
            val ledger = node("topic:storage > ledger")
            val systems = mutableListOf<String>()
            val summarizer =
                diffSummarizer({ request ->
                    systems += request.messages.first().content
                    val nodes = JsonParser.parseString(request.messages.last().content).asJsonObject.getAsJsonArray("nodes")
                    Completion(
                        "{\"summaries\":[${nodes.joinToString {
                            "{\"id\":${it.asJsonObject["id"]},\"segments\":[{\"text\":\"Generated ${systems.size}\",\"from\":[\"1\"]}]}"
                        }}]}",
                    )
                }, null)

            suspend fun run(
                start: ReviewSummaries,
                request: ContextSummaryRequest,
            ) {
                val save = state.scopedSummarySave(ReviewSummaryTarget.TOPICS)
                var current = start
                summarizer.run(start, "", save = { entries ->
                    current = current.summarize(entries, reuseSingleChildren = false)
                    save(current, request.nodeIds)
                    current
                }, nodeIds = request.nodeIds, instructions = request.instructions, reuseSingleChildren = !request.regenerate)
            }

            val seeded = seedTopicSummaries(state.topicSummaries, state.summaries)
            val fill = fillSummaryRequest(seeded, wallet)
            assertEquals(setOf(wallet.id, node("file:b.kt").id), fill.nodeIds)
            run(seeded, fill)
            assertNotNull(state.topicSummaries.text(wallet.id))
            // The seeded file summary the topic was written from is saved with it; the rest of the hierarchy waits.
            assertEquals("Existing summary", state.topicSummaries.text(node("file:a.kt").id))
            assertNull(state.topicSummaries.text(storage.id))
            assertNull(state.topicSummaries.text(node("file:c.kt").id))
            assertNull(state.topicSummaries.text(node("file:d.kt").id))
            assertNotNull(
                state.summaries.text(
                    state.summaries.tree.nodes
                        .single { it.path == "b.kt" && it.kind == SummaryKind.FILE }
                        .id,
                ),
            )

            // A higher level fills only what is still missing beneath it.
            val partial = seedTopicSummaries(state.topicSummaries, state.summaries)
            val level = fillSummaryRequest(partial, storage)
            assertEquals(setOf(storage.id, ledger.id, node("file:c.kt").id), level.nodeIds)
            run(partial, level)
            assertNotNull(state.topicSummaries.text(storage.id))
            assertNull(state.topicSummaries.text(node("file:d.kt").id))

            val filled = seedTopicSummaries(state.topicSummaries, state.summaries)
            val files = tree.nodes.filter { it.kind == SummaryKind.FILE }.associate { it.id to filled.text(it.id) }
            val request = resummaryRequest(filled, storage, recursive = true, "Focus on balances") { it.isTopicBranch }
            assertEquals(setOf(storage.id, wallet.id, ledger.id), request.nodeIds)
            val before = systems.size
            run(filled.without(request.nodeIds), request)
            assertTrue(systems.drop(before).all { it.contains("Focus on balances") })
            assertEquals("Generated ${systems.size}", state.topicSummaries.text(storage.id))
            assertNotEquals(filled.text(wallet.id), state.topicSummaries.text(wallet.id))
            assertNotEquals(filled.text(ledger.id), state.topicSummaries.text(ledger.id))
            assertNotEquals(files[node("file:c.kt").id], state.topicSummaries.text(ledger.id))
            files.forEach { (id, text) -> assertEquals(text, state.topicSummaries.text(id)) }

            // A run that finishes after the topics changed saves nothing.
            val stale = state.topicSummaries
            val saveStale = state.scopedSummarySave(ReviewSummaryTarget.TOPICS)
            state.assignTopic(state.revision, "d.kt", "Storage > Wallet")
            val reclassified = state.topicSummaries
            saveStale(ReviewSummaries(stale.tree, mapOf(0 to "Late")), setOf(0))
            assertSame(reclassified, state.topicSummaries)
        }

    @Test fun `topic metadata survives identity changes and large topic sets`() =
        runBlockingWithTimeout {
            val files = (1..10).flatMap { topic -> (1..10).map { file("T$topic/F$it.kt") } }
            val topics = ReviewTopics(files, files.associate { it.path to it.path.substringBefore('/') })
            // UI identities may change without changing the meaning of requests.
            val tree = ReviewSummaryTree(buildTopicSummaryTree(topics).nodes.map { it.copy(identity = "ui-node-${it.id}") })
            assertTrue(tree.nodes.filter { it.kind == SummaryKind.FILE }.none { it.isTopicBranch })
            assertTrue(tree.nodes.filter { it.kind != SummaryKind.FILE }.all { it.isTopicBranch })
            var current = ReviewSummaries(tree)
            val seen = mutableSetOf<Pair<String, String>>()
            val summarizer =
                diffSummarizer({ request ->
                    val nodes = JsonParser.parseString(request.messages.last().content).asJsonObject.getAsJsonArray("nodes")
                    val system = request.messages.first().content
                    val guidance = system.indexOf("This request describes an existing topic hierarchy.")
                    val focus = system.indexOf("The user asked to focus on: reliability")
                    val query = system.indexOf("The reader is exploring this query: persistence")
                    assertTrue(focus >= 0)
                    assertTrue(query > focus)
                    nodes.map { it.asJsonObject }.forEach { node ->
                        val kind = node["kind"].asString
                        if (kind == "file") {
                            assertEquals(-1, guidance)
                            assertTrue(node.has("location"))
                            assertFalse(node.has("topic_path"))
                        } else {
                            assertTrue(guidance >= 0 && guidance < focus)
                            assertFalse(node.has("location"))
                            seen += kind to node["topic_path"].asString
                            node["children"].asJsonArray.map { it.asJsonObject }.forEach { child ->
                                if (child["kind"].asString != "file") assertTrue(child.has("topic_path"))
                            }
                        }
                    }
                    Completion(
                        "{\"summaries\":[" +
                            nodes.joinToString {
                                "{\"id\":${it.asJsonObject["id"]},\"segments\":[{\"text\":\"Generated summary\",\"from\":[\"1\"]}]}"
                            } + "]}",
                    )
                }, null, ReviewSummaryOptions(concurrency = 1))
            // Exercise every branch's request metadata even when the fake returns identical summaries for all files.
            val run =
                summarizer.run(
                    current,
                    "reliability",
                    {
                        current = current.summarize(it)
                        current
                    },
                    queryContext = "persistence",
                    reuseSingleChildren = false,
                )
            assertTrue(run.summaries.complete)
            assertTrue("root" to "" in seen)
            assertTrue("group" to "" in seen)
            assertTrue("group" to "T1" in seen)
            assertTrue("topic" to "T1" in seen)
        }

    @Test fun `changed membership invalidates affected topics while unrelated summaries survive`() {
        val files = listOf(file("a.kt"), file("b.kt"), file("c.kt"))
        val topics = ReviewTopics(files, mapOf("a.kt" to "Storage > Wallet", "b.kt" to "Storage > Wallet", "c.kt" to "UI > Checkout"))
        val tree = buildTopicSummaryTree(topics)
        val complete = ReviewSummaries(tree, tree.nodes.associate { it.id to it.identity })
        val next = complete.retainedIn(buildTopicSummaryTree(topics.assign("a.kt", "Storage > Account")))
        assertNull(
            next.text(
                next.tree.nodes
                    .single { it.identity == "topic:storage" }
                    .id,
            ),
        )
        assertEquals(
            "topic:ui",
            next.text(
                next.tree.nodes
                    .single { it.identity == "topic:ui" }
                    .id,
            ),
        )
        val edited = complete.retainedIn(buildTopicSummaryTree(topics.retainedIn(listOf(file("a.kt", "2"), files[1], files[2]))))
        // The remaining single-file branch may reuse its unchanged file summary.
        assertNotEquals(
            "topic:storage",
            edited.text(
                edited.tree.nodes
                    .single { it.identity == "topic:storage" }
                    .id,
            ),
        )
        assertEquals(
            "topic:ui",
            edited.text(
                edited.tree.nodes
                    .single { it.identity == "topic:ui" }
                    .id,
            ),
        )
    }

    @Test fun `reading tree drops groups and reads shared file summaries and exact file set summaries`() {
        val files = (1..10).map { file("F$it.kt") }
        val topics = ReviewTopics(files, files.associate { it.path to "Storage > Wallet" })
        val grouped = ReviewSummaries(buildTopicSummaryTree(topics))
        assertTrue(grouped.tree.nodes.any { it.kind == SummaryKind.GROUP })
        val sharedTree = buildSummaryTree(files)
        val shared =
            ReviewSummaries(sharedTree).summarize(
                sharedTree.nodes.associate {
                    it.id to if (it.kind == SummaryKind.FILE) "Shared ${it.path}." else "Every wallet file in ${it.label}."
                },
            )
        val reading = topicReadingSummaries(grouped, shared)
        val tree = reading.tree
        assertTrue(tree.nodes.none { it.kind == SummaryKind.GROUP })
        val wallet = tree.nodes.single { it.identity == "topic:storage > wallet" }
        // The topic's children are the files beside it in the hierarchy, in pre-order.
        assertEquals(files.map { "file:${it.path}" }.sorted(), wallet.children.map { tree[it].identity })
        tree.nodes.forEach { node ->
            node.parent?.let {
                assertTrue(it < node.id)
                assertTrue(node.id in tree[it].children)
            }
        }
        assertEquals("Shared F3.kt.", reading.text(tree.nodes.single { it.identity == "file:F3.kt" }.id))
        assertEquals("Every wallet file in ${sharedTree.root.label}.", reading.text(wallet.id))
    }

    @Test fun `grouping summaries share file summaries with main and topic trees while keeping independent group nodes`() =
        runBlockingWithTimeout {
            val state = DiffReviewState()
            state.update(ReviewSnapshot(listOf(file("storage/file.kt"), file("network/http.kt")), emptyList()))
            state.assignTopic(state.revision, "storage/file.kt", "Storage > File > Errors handling")
            state.assignTopic(state.revision, "network/http.kt", "Network > Http > Errors handling")
            state.assignGrouping(state.revision, "storage/file.kt", "Errors handling > Storage > File")
            state.assignGrouping(state.revision, "network/http.kt", "Errors handling > Network > Http")
            val existingFile =
                state.summaries.tree.nodes
                    .single { it.path == "storage/file.kt" && it.kind == SummaryKind.FILE }
            state.summarize(state.revision, mapOf(existingFile.id to "Existing storage summary"))
            val summarizer =
                diffSummarizer({ request ->
                    val nodes = JsonParser.parseString(request.messages.last().content).asJsonObject.getAsJsonArray("nodes")
                    Completion(
                        "{\"summaries\":[${nodes.joinToString {
                            "{\"id\":${it.asJsonObject["id"]},\"segments\":[{\"text\":\"Grouped summary\",\"from\":[\"1\"]}]}"
                        }}]}",
                    )
                }, null)
            val run = summarizer.run(state.startGroupingSummaries(state.revision), "", { state.summarizeGrouping(state.revision, it) })
            assertTrue(run.summaries.complete)
            val topGroup =
                state.groupingSummaries.tree.nodes
                    .single { it.identity == "topic:errors handling" }
            assertEquals("Grouped summary", state.groupingSummaries.text(topGroup.id))
            // File summaries written during grouping summary generation are shared back into the main Summaries tree and Topics seeding.
            assertTrue(
                state.summaries.tree.nodes
                    .filter { it.kind == SummaryKind.FILE }
                    .all { state.summaries.text(it.id) != null },
            )
            val seededTopics = state.startTopicSummaries(state.revision)
            assertTrue(
                seededTopics.tree.nodes
                    .filter { it.kind == SummaryKind.FILE }
                    .all { seededTopics.text(it.id) != null },
            )
        }

    @Test fun `topic and grouping regeneration keeps single-child custom prose across batches`() =
        runBlockingWithTimeout {
            val state = DiffReviewState()
            state.update(ReviewSnapshot(listOf(file("a.kt"), file("b.kt")), emptyList()))
            state.assignTopic(state.revision, "a.kt", "Storage > Wallet")
            state.assignTopic(state.revision, "b.kt", "Storage > Ledger")
            state.assignGrouping(state.revision, "a.kt", "Errors > Wallet")
            state.assignGrouping(state.revision, "b.kt", "Errors > Ledger")
            val fileA =
                state.summaries.tree.nodes
                    .single { it.path == "a.kt" && it.kind == SummaryKind.FILE }
            val fileB =
                state.summaries.tree.nodes
                    .single { it.path == "b.kt" && it.kind == SummaryKind.FILE }
            state.summarize(state.revision, mapOf(fileA.id to "File A summary.", fileB.id to "File B summary."))

            var counter = 0
            val summarizer =
                diffSummarizer({ request ->
                    val nodes = JsonParser.parseString(request.messages.last().content).asJsonObject.getAsJsonArray("nodes")
                    Completion(
                        "{\"summaries\":[${nodes.joinToString {
                            val id = it.asJsonObject["id"].asInt
                            "{\"id\":$id,\"segments\":[{\"text\":\"Custom prose ${++counter} for $id.\",\"from\":[\"1\"]}]}"
                        }}]}",
                    )
                }, null, ReviewSummaryOptions(foldersPerRequest = 1, concurrency = 1))

            suspend fun verifyHierarchy(
                parentIdentity: String,
                walletIdentity: String,
                ledgerIdentity: String,
                startSeeded: () -> ReviewSummaries,
                initialSummarize: (Map<Int, dev.insight.review.Summary>) -> ReviewSummaries,
                summaryTarget: ReviewSummaryTarget,
            ) {
                // Seed and complete initial summaries so single-child subtopics start with relayed file summaries.
                summarizer.run(startSeeded(), "", initialSummarize)
                val seeded = startSeeded()
                val tree = seeded.tree

                fun node(identity: String) = tree.nodes.single { it.identity == identity }
                val parent = node(parentIdentity)
                val wallet = node(walletIdentity)
                val ledger = node(ledgerIdentity)
                val fileANode = node("file:a.kt")
                val fileBNode = node("file:b.kt")
                assertEquals("File A summary.", seeded.text(wallet.id))
                assertEquals("File B summary.", seeded.text(ledger.id))

                suspend fun regenerate(
                    target: dev.insight.review.SummaryNode,
                    recursive: Boolean,
                ): ReviewSummaries {
                    val replace = state.scopedSummarySave(summaryTarget)
                    val latest = startSeeded()
                    val request = resummaryRequest(latest, target, recursive, "Focus on invariants") { it.isTopicBranch }
                    var working = latest.without(request.nodeIds)
                    replace(working, request.nodeIds)
                    summarizer.run(working, "", save = { entries ->
                        working = working.summarize(entries, reuseSingleChildren = false)
                        replace(working, request.nodeIds)
                        working
                    }, nodeIds = request.nodeIds, instructions = request.instructions, reuseSingleChildren = !request.regenerate)
                    return working
                }

                // Recursive regeneration saves Wallet, Ledger, and Parent in separate batches.
                val expectedRecursive = regenerate(parent, recursive = true)
                val afterRecursive = startSeeded()
                assertEquals(expectedRecursive.text(wallet.id), afterRecursive.text(wallet.id))
                assertEquals(expectedRecursive.text(ledger.id), afterRecursive.text(ledger.id))
                assertEquals(expectedRecursive.text(parent.id), afterRecursive.text(parent.id))
                assertNotEquals("File A summary.", afterRecursive.text(wallet.id))
                assertNotEquals("File B summary.", afterRecursive.text(ledger.id))
                assertEquals("File A summary.", afterRecursive.text(fileANode.id))
                assertEquals("File B summary.", afterRecursive.text(fileBNode.id))

                // A follow-up single-node regeneration of Ledger must not overwrite Wallet's custom prose.
                val walletBeforeFollowUp = afterRecursive.text(wallet.id)
                val expectedFollowUp = regenerate(ledger, recursive = false)
                val afterFollowUp = startSeeded()
                assertEquals(walletBeforeFollowUp, afterFollowUp.text(wallet.id))
                assertEquals(expectedFollowUp.text(ledger.id), afterFollowUp.text(ledger.id))
            }

            verifyHierarchy(
                parentIdentity = "topic:storage",
                walletIdentity = "topic:storage > wallet",
                ledgerIdentity = "topic:storage > ledger",
                startSeeded = { state.startTopicSummaries(state.revision) },
                initialSummarize = { state.summarizeTopics(state.revision, it) },
                summaryTarget = ReviewSummaryTarget.TOPICS,
            )
            verifyHierarchy(
                parentIdentity = "topic:errors",
                walletIdentity = "topic:errors > wallet",
                ledgerIdentity = "topic:errors > ledger",
                startSeeded = { state.startGroupingSummaries(state.revision) },
                initialSummarize = { state.summarizeGrouping(state.revision, it) },
                summaryTarget = ReviewSummaryTarget.GROUPING,
            )
        }
}
