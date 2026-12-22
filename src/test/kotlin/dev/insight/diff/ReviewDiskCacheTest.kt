package dev.insight.diff

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.util.xmlb.XmlSerializer
import dev.insight.codereview.CodeFile
import dev.insight.codereview.CodeReviewState
import dev.insight.codereview.CodeScope
import dev.insight.codereview.CodeSnapshot
import dev.insight.codereview.reviewCacheContext
import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewedFiles
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
import dev.insight.review.TopicTreeSummaries
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.chatFocus
import dev.insight.review.current
import dev.insight.review.reviewFingerprint
import dev.insight.review.reviewJson
import dev.insight.review.summarize
import dev.insight.review.summarizeGrouping
import dev.insight.review.summarizeTopics
import dev.insight.review.topicReadingSummaries
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class ReviewDiskCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val directory get() = temp.root.toPath().resolve(".insight/review-cache")

    private fun cache() = ReviewDiskCache(directory)

    private val marks = ReviewedMarkStore()

    private fun snapshot(text: String = "fun a() = 1") = CodeSnapshot(CodeScope("", "/repo"), listOf(CodeFile("a.kt", "/repo/a.kt", text)))

    private fun code(snapshot: CodeSnapshot = snapshot()) = CodeReviewState(cache = cache(), marks = marks).apply { update(snapshot) }

    private fun fill(
        current: () -> ReviewSummaries,
        save: (Map<Int, String>) -> Unit,
    ) {
        while (!current().complete) save(current().ready().associateWith { "Generated summary $it" })
    }

    @Test fun `background cache restores cold slots and flushes the latest merged results on shutdown`() =
        runBlockingWithTimeout {
            val snapshot = snapshot()
            val otherScope = snapshot.copy(scope = CodeScope("other", "/repo/other"))
            val original = code(snapshot)
            fill({ original.summaries }) { original.summarize(original.revision, it) }

            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))

            suspend fun open(next: CodeSnapshot) =
                CodeReviewState(cache = disk).apply {
                    preloadCache(next.reviewCacheContext)
                    update(next)
                }
            try {
                val first = open(snapshot)
                assertEquals(original.summaries.text(0), first.summaries.text(0))
                val second = open(snapshot)
                second.assignTopic(second.revision, "a.kt", "Application > Values")
                first.clearSummaries()
                val other = open(otherScope)
                fill({ other.summaries }) { other.summarize(other.revision, it) }
                assertEquals(second.topics.labels, open(snapshot).topics.labels)
            } finally {
                job.cancelAndJoin()
            }

            val restored = code(snapshot)
            assertFalse(restored.summaries.complete)
            assertEquals(mapOf("a.kt" to "Application > Values"), restored.topics.labels)
            assertTrue(code(otherScope).summaries.complete)
        }

    @Test fun `focused code chat keeps the chosen version over cached summaries until generated in this tab`() {
        val snapshot = snapshot().let { it.copy(files = it.files + CodeFile("b.kt", "/repo/b.kt", "fun b() = 2")) }
        val original = code(snapshot)
        fill({ original.summaries }) { original.summarize(original.revision, it) }
        val chosen = original.summaries.summarize(mapOf(0 to "Chosen version"))
        val focus = chatFocus(chosen.tree.root, chosen)
        val chat = code(snapshot)

        fun current() = focus.current(snapshot.byPath.keys, chat.summaries, chat.topicSummaries)
        assertEquals("Chosen version", current().context.single().text)
        val file =
            chat.summaries.tree.nodes
                .first { it.kind == SummaryKind.FILE }
        chat.summarize(chat.revision, mapOf(file.id to "New file summary"))
        assertEquals("Chosen version", current().context.single().text)
        // Writing even the same text as the cache is a deliberate replacement of the chosen version.
        val cachedRoot = original.summaries.text(0)!!
        chat.summarize(chat.revision, mapOf(0 to cachedRoot))
        assertEquals(cachedRoot, current().context.single().text)
        chat.update(snapshot.copy(files = snapshot.files + CodeFile("c.kt", "/repo/c.kt", "fun c() = 3")))
        val fileFocus = chatFocus(chosen.tree[file.id], chosen)
        assertEquals(
            "New file summary",
            fileFocus
                .current(chat.snapshot.byPath.keys, chat.summaries, chat.topicSummaries)
                .context
                .last()
                .text,
        )
    }

    @Test fun `focused diff chat keeps chosen topic and file summaries over restored and seeded text`() {
        val files = listOf("a.kt", "b.kt").map { ReviewFile(it, "/repo/$it", null, "modified", "patch", "hash") }
        val snapshot = ReviewSnapshot(files, emptyList())

        fun load() = DiffReviewState(cache = cache()).apply { update(snapshot) }
        val original = load()
        fill({ original.summaries }) { original.summarize(original.revision, it) }
        files.forEach { original.assignTopic(original.revision, it.path, "Application > Values") }
        val reading = topicReadingSummaries(original.topicSummaries, original.summaries)
        val chosen = reading.summarize(reading.tree.nodes.associate { it.id to "Chosen ${it.identity}" }, reuseSingleChildren = false)
        val node = chosen.tree.nodes.first { it.kind == SummaryKind.FILE }
        val focus = chatFocus(node, chosen)
        val chat = load()

        fun current() = focus.current(files.mapTo(hashSetOf()) { it.path }, chat.summaries, chat.topicSummaries)
        assertEquals(focus.context, current().context)
        chat.startTopicSummaries(chat.revision)
        assertEquals(focus.context, current().context)
        val restored = load()
        assertEquals(
            focus.context,
            focus.current(files.mapTo(hashSetOf()) { it.path }, restored.summaries, restored.topicSummaries).context,
        )
        val file =
            chat.summaries.tree.nodes
                .single { it.path == node.path }
        chat.summarize(chat.revision, mapOf(file.id to "New file summary"))
        assertEquals(focus.context.dropLast(1).map { it.text } + "New file summary", current().context.map { it.text })
        val topic =
            chat.topicSummaries.tree.nodes
                .single { it.identity == "topic:application > values" }
        chat.summarizeTopics(chat.revision, mapOf(topic.id to "New topic summary"))
        assertEquals(listOf("New topic summary", "New file summary"), current().context.map { it.text })
    }

    @Test fun `code summaries topics and filled hierarchy survive fresh cache and state instances`() {
        val state = code()
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        state.assignTopic(state.revision, "a.kt", "Application > Values")
        state.startTopicSummaries(state.revision)
        fill({ state.topicSummaries }) { state.summarizeTopics(state.revision, it) }
        val restored = code()
        assertTrue(restored.summaries.complete)
        assertEquals(state.summaries.text(0), restored.summaries.text(0))
        assertEquals(state.topics.labels, restored.topics.labels)
        assertTrue(restored.topicSummaries.complete)
        assertEquals(state.topicSummaries.text(0), restored.topicSummaries.text(0))
        assertTrue(restored.notes.isEmpty())
        assertTrue(restored.sources.isEmpty())
    }

    @Test fun `older summary rules are invalidated without losing topics or review marks`() {
        val state = code()
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        state.assignTopic(state.revision, "a.kt", "Application > Values")
        val leaf =
            state.summaries.tree.nodes
                .single { it.kind == SummaryKind.FILE }
        state.setReviewed(leaf, true)
        val file = Files.walk(directory).use { paths -> paths.filter { it.toString().endsWith(".json") }.findFirst().get() }
        val root = JsonParser.parseString(Files.readString(file)).asJsonObject
        // Previous releases stored generated summaries directly under the evidence key.
        root.getAsJsonObject("value").add(
            "summaries",
            JsonObject().apply {
                state.summaries.tree.nodes
                    .forEach { addProperty(it.key, Summary.plain("Old interpretation").encode()) }
            },
        )
        Files.writeString(file, root.toString())
        val restored = code()
        assertEquals(0, restored.summaries.count)
        assertEquals(state.topics.labels, restored.topics.labels)
        assertTrue(
            restored.reviewed.isReviewed(
                restored.summaries.tree.nodes
                    .single { it.kind == SummaryKind.FILE },
            ),
        )
    }

    @Test fun `same length edit misses its entries while the previous snapshot stays restorable`() {
        val state = code()
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        state.assignTopic(state.revision, "a.kt", "Application > Values")
        val changed = code(snapshot("fun a() = 2"))
        assertEquals(0, changed.summaries.count)
        assertTrue(changed.topics.labels.isEmpty())
        assertEquals(0, changed.topicSummaries.count)
        fill({ changed.summaries }) { changed.summarize(changed.revision, it.mapValues { Summary.plain("Updated summary") }) }
        assertEquals("Updated summary", code(snapshot("fun a() = 2")).summaries.text(0))
        // Reverting the edit finds the older entries again, since a slot keeps the results of earlier snapshots.
        assertEquals(state.summaries.text(0), code().summaries.text(0))
    }

    @Test fun `partial progress is restored and regeneration clears the disk result`() {
        val next = snapshot().let { it.copy(files = it.files + CodeFile("b.kt", "/repo/b.kt", "fun b() = 2")) }
        val state = code(next)
        val id = state.summaries.ready().first()
        state.summarize(state.revision, mapOf(id to "First file"))
        assertEquals("First file", code(next).summaries.text(id))
        assertFalse(code(next).summaries.complete)
        state.clearSummaries()
        assertEquals(0, code(next).summaries.count)
    }

    @Test fun `diff results survive restart and moved refs but changed evidence invalidates them`() {
        val file = ReviewFile("a.kt", "/repo/a.kt", null, "modified", "-1\n+2", "hash1")
        val snapshot = ReviewSnapshot(listOf(file), emptyList())

        fun load(next: ReviewSnapshot = snapshot) = DiffReviewState(cache = cache()).apply { update(next) }
        val state = load()
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        state.assignTopic(state.revision, "a.kt", "Application > Values")
        state.startTopicSummaries(state.revision)
        fill({ state.topicSummaries }) { state.summarizeTopics(state.revision, it) }
        state.assignGrouping(state.revision, "a.kt", "Errors handling > Application > Values")
        state.startGroupingSummaries(state.revision)
        fill({ state.groupingSummaries }) { state.summarizeGrouping(state.revision, it) }
        // The diff panel first gives a new tab its empty loading snapshot.
        val loading = load(ReviewSnapshot(emptyList(), emptyList()))
        loading.update(snapshot)
        assertTrue(loading.summaries.complete)
        assertTrue(load().summaries.complete)
        assertTrue(load().topics.complete)
        assertTrue(load().topicSummaries.complete)
        assertTrue(load().grouping.complete)
        assertEquals(mapOf("a.kt" to "Errors handling > Application > Values"), load().grouping.labels)
        assertTrue(load().groupingSummaries.complete)
        // Same request and evidence: the diff is identical, so a moved ref keeps the results, as it does in a live review.
        assertTrue(load(snapshot.copy(comparison = ReviewComparison(baseRevision = "new-head"))).summaries.complete)
        assertEquals(
            0,
            load(
                snapshot.copy(comparison = ReviewComparison(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "dev"))),
            ).summaries.count,
        )
        assertEquals(0, load(snapshot.copy(files = listOf(file.copy(fingerprint = "hash2")))).summaries.count)
    }

    @Test fun `project caches are isolated`() {
        val state = code()
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        val other = CodeReviewState(cache = ReviewDiskCache(temp.root.toPath().resolve("other"))).apply { update(snapshot()) }
        assertEquals(0, other.summaries.count)
    }

    @Test fun `corrupt unsupported and unwritable cache entries are harmless misses`() {
        val disk = cache()
        disk.write("test", "slot", "hash", JsonPrimitive("saved"))
        assertEquals("saved", cache().read("test", "slot", "hash")?.asString)
        assertNull(disk.read("test", "slot", "new-hash"))
        val file = Files.walk(directory).use { paths -> paths.filter { it.toString().endsWith(".json") }.findFirst().get() }
        Files.writeString(file, "{broken")
        assertNull(disk.read("test", "slot", "hash"))
        Files.writeString(file, "{\"version\":999,\"fingerprint\":\"hash\",\"value\":\"old\"}")
        assertNull(disk.read("test", "slot", "hash"))
        val blocked = temp.newFile("blocked").toPath()
        ReviewDiskCache(blocked).write("test", "slot", "hash", JsonPrimitive("ignored"))
        assertNull(ReviewDiskCache(blocked).read("test", "slot", "hash"))
    }

    @Test fun `generated cache does not write gitignore files into its directory`() {
        cache().write("test", "slot", "hash", JsonPrimitive("saved"))
        assertFalse(Files.exists(directory.resolve(".gitignore")))
        assertFalse(Files.exists(directory.parent.resolve(".gitignore")))
        assertEquals("saved", cache().read("test", "slot", "hash")?.asString)
    }

    @Test fun `review marks survive workspace state serialization and merge targeted changes`() {
        val first = ReviewedMarkStore()
        first.set("code", listOf("a", "b"), true)
        val xml = XmlSerializer.serialize(first.state)
        val reopened =
            ReviewedMarkStore().apply {
                loadState(XmlSerializer.deserialize(xml, ReviewedMarkStore.SavedState::class.java))
            }
        reopened.set("code", listOf("a"), false)
        reopened.set("diff", listOf("c"), true)
        assertEquals(setOf("b"), reopened.keys("code"))
        assertEquals(setOf("c"), reopened.keys("diff"))
        assertEquals(setOf("a", "b"), first.keys("code"))
    }

    @Test fun `review marks restore without a generated result cache`() {
        val first = CodeReviewState(marks = marks).apply { update(snapshot()) }
        first.setReviewed(first.summaries.tree.root, true)
        val reopened = CodeReviewState(marks = marks).apply { update(snapshot()) }
        assertTrue(reopened.reviewed.isReviewed(reopened.summaries.tree.root))
    }

    @Test fun `legacy review marks import once even after the last mark is cleared and workspace state reloads`() {
        val snapshot = snapshot()
        val scope = snapshot.scope
        val slot = reviewJson.toJson(listOf("code", null, listOf(scope.path, scope.entry, scope.excludes)))
        val mark = ReviewedFiles.key(snapshot.files.single())
        cache().write(
            "results",
            slot,
            slot,
            JsonObject().apply {
                add("reviewed", JsonObject().apply { addProperty(mark, "true") })
            },
        )
        val state = CodeReviewState(cache = cache()).apply { update(snapshot) }
        fill({ state.summaries }) { state.summarize(state.revision, it) }

        fun load(store: ReviewedMarkStore) = CodeReviewState(cache = cache(), marks = store).apply { update(snapshot) }
        val first = load(marks)
        assertTrue(first.reviewed.isReviewed("a.kt"))
        assertTrue(first.summaries.complete)
        first.setReviewedPaths(listOf("a.kt"), false)
        assertFalse(load(marks).reviewed.isReviewed("a.kt"))

        val xml = XmlSerializer.serialize(marks.state)
        val reopened =
            ReviewedMarkStore().apply {
                loadState(XmlSerializer.deserialize(xml, ReviewedMarkStore.SavedState::class.java))
            }
        assertFalse(load(reopened).reviewed.isReviewed("a.kt"))
        assertNotNull(cache().read("results", slot, slot))
    }

    @Test fun `opening scopes with no legacy marks does not persist empty scopes`() {
        code()
        assertTrue(marks.state.scopes.isEmpty())
    }

    private fun writeLegacyMarks(vararg slots: String) {
        for (slot in slots) {
            cache().write(
                "results",
                slot,
                slot,
                JsonObject().apply {
                    add("reviewed", JsonObject().apply { addProperty("mark-$slot", "true") })
                    add("summaries", JsonObject().apply { addProperty("summary", "generated") })
                },
            )
        }
    }

    private fun ReviewedMarkStore.reloaded() =
        ReviewedMarkStore().also {
            it.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(state), ReviewedMarkStore.SavedState::class.java))
        }

    @Test fun `legacy marks of loaded and unopened scopes survive a cache clear in the mark store`() =
        runBlockingWithTimeout {
            writeLegacyMarks("loaded", "unopened")
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job), marks)
            try {
                disk.preload("loaded")
                assertTrue(marks.isLegacyImported)
                disk.clear()

                assertFalse(Files.exists(directory))
                assertFalse("no archive is written next to the cache", Files.exists(directory.parent.resolve("legacy-reviewed-marks")))
                assertEquals(0, disk.results("loaded") { it.getValue(ReviewDiskCache.SUMMARIES).size })
                val reopened = marks.reloaded()
                assertEquals(setOf("mark-loaded"), reopened.keys("loaded"))
                assertEquals(setOf("mark-unopened"), reopened.keys("unopened"))
                assertTrue(reopened.isLegacyImported)
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test fun `clearing the cache imports legacy marks even when no scope was opened`() {
        writeLegacyMarks("unopened")
        ReviewDiskCache(directory, null, marks).clear()
        assertFalse(Files.exists(directory))
        assertEquals(setOf("mark-unopened"), marks.keys("unopened"))
    }

    @Test fun `damaged legacy results are skipped so saves and clearing still work`() {
        writeLegacyMarks("healthy", "damaged", "foreign")
        val dir = directory.resolve(reviewFingerprint("results"))
        val damaged = dir.resolve("${reviewFingerprint("damaged")}.json")
        Files.writeString(damaged, "{")
        Files.write(dir.resolve("${reviewFingerprint("foreign")}.json"), byteArrayOf(0xC3.toByte(), 0x28))

        val disk = ReviewDiskCache(directory, null, marks)
        disk.results("damaged", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["new"] = "New summary" }
        assertTrue(marks.isLegacyImported)
        assertEquals(setOf("mark-healthy"), marks.keys("healthy"))
        assertEquals(emptySet<String>(), marks.keys("damaged"))
        assertTrue(Files.readString(damaged).contains("New summary"))
        disk.clear()
        assertFalse(Files.exists(directory))
    }

    @Test fun `unreadable legacy results protect saved marks until migration can be retried`() {
        writeLegacyMarks("healthy", "unreadable")
        val dir = directory.resolve(reviewFingerprint("results"))
        val healthy = dir.resolve("${reviewFingerprint("healthy")}.json")
        val unreadable = dir.resolve("${reviewFingerprint("unreadable")}.json")
        val originalHealthy = Files.readString(healthy)
        val originalUnreadable = Files.readString(unreadable)
        val permissions = Files.getPosixFilePermissions(unreadable)
        Files.setPosixFilePermissions(unreadable, emptySet())
        // A privileged user reads the file anyway, so there is no I/O failure to retry.
        org.junit.Assume.assumeFalse(Files.isReadable(unreadable))

        val disk = ReviewDiskCache(directory, null, marks)
        disk.results("healthy", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["new"] = "New summary" }
        disk.results("unreadable", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["new"] = "New summary" }
        assertFalse(marks.isLegacyImported)
        assertEquals(originalHealthy, Files.readString(healthy))
        assertThrows(IOException::class.java) { disk.clear() }

        Files.setPosixFilePermissions(unreadable, permissions)
        assertEquals(originalUnreadable, Files.readString(unreadable))
        disk.results("healthy", save = true) { }
        assertTrue(marks.isLegacyImported)
        assertEquals(setOf("mark-healthy"), marks.keys("healthy"))
        assertEquals(setOf("mark-unreadable"), marks.keys("unreadable"))
        assertTrue(Files.readString(healthy).contains("New summary"))
        val recovered = cache().read("results", "unreadable", "unreadable")!!.asJsonObject
        assertEquals("true", recovered.getAsJsonObject("reviewed").get("mark-unreadable").asString)
    }

    @Test fun `marks edited while import is pending merge with untouched legacy marks after restart`() {
        marks.set("scope", listOf("add"), true, mergeLegacy = true)
        marks.set("scope", listOf("remove"), false, mergeLegacy = true)
        val reopened = marks.reloaded()
        val legacy = setOf("keep", "remove")
        assertEquals(setOf("add", "keep"), reopened.keys("scope", legacy))
        reopened.importLegacyMarks(mapOf(reviewFingerprint("scope") to legacy))
        assertEquals(setOf("add", "keep"), reopened.keys("scope"))
    }

    @Test fun `legacy import keeps newer marks of scopes the store already has and runs once`() {
        writeLegacyMarks("kept", "imported")
        marks.set("kept", listOf("newer"), true)
        cache().importLegacyMarks(marks)
        assertEquals(setOf("newer"), marks.keys("kept"))
        assertEquals(setOf("mark-imported"), marks.keys("imported"))

        marks.set("imported", listOf("mark-imported"), false)
        cache().importLegacyMarks(marks)
        assertTrue(marks.keys("imported").isEmpty())
    }

    @Test fun `clearing all marks does not resurrect legacy marks after workspace state reloads`() {
        writeLegacyMarks("loaded", "unopened")
        cache().importLegacyMarks(marks)
        assertEquals(setOf("mark-loaded"), marks.keys("loaded"))

        marks.clear()
        val reopened = marks.reloaded()
        cache().importLegacyMarks(reopened)
        assertTrue(reopened.keys("loaded").isEmpty())
        assertTrue(reopened.keys("unopened").isEmpty())
        assertEquals(ReviewedMarkStore.Summary(0, 0), reopened.summary())
        reopened.set("loaded", listOf("new"), true)
        assertEquals(setOf("new"), reopened.keys("loaded"))
    }

    @Test fun `clearing marks before any import also discards legacy marks`() {
        writeLegacyMarks("unopened")
        marks.clear()
        cache().importLegacyMarks(marks)
        assertTrue(marks.keys("unopened").isEmpty())
    }

    @Test fun `clearing a linked cache directory removes only the link`() {
        val target = temp.root.toPath().resolve("target")
        val kept = Files.createDirectories(target.resolve("sub")).resolve("kept.json")
        Files.writeString(kept, "{}")
        Files.createDirectories(directory.parent)
        Files.createSymbolicLink(directory, target)

        ReviewDiskCache.clearDirectory(directory)

        assertFalse(Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(kept))
    }

    @Test fun `assigned topics are saved one by one without dropping labels of a snapshot beyond the entry limit`() {
        val files = List(ReviewCacheSession.MAX_ENTRIES + 3) { ReviewFile("f$it.kt", "/repo/f$it.kt", null, "modified", "patch", "1") }
        val disk = cache()
        val session = ReviewCacheSession(disk, "diff").apply { load("scope") }
        var topics = ReviewTopics(files, files.dropLast(2).associate { it.path to "Core > Auth" })
        for (file in files.takeLast(3)) {
            val previous = topics
            topics = previous.assign(file.path, "Docs > Guide")
            session.saveAssignment(ReviewDiskCache.TOPICS, previous, topics, file.path)
        }
        val restored = ReviewCacheSession(cache(), "diff").apply { load("scope") }.restoreTopics(ReviewTopics(files))
        assertEquals(topics.labels, restored.labels)
    }

    @Test fun `topic summary tree is built once for a burst of assignments`() {
        val files = List(20) { ReviewFile("f$it.kt", "/repo/f$it.kt", null, "modified", "patch", "1") }
        var topics = ReviewTopics(files)
        var builds = 0
        val summaries =
            TopicTreeSummaries(topics) {
                builds++
                buildTopicSummaryTree(it)
            }
        for (file in files) {
            topics = topics.assign(file.path, "Core > Auth")
            summaries.follow(topics)
        }
        assertEquals(1, builds)
        assertEquals(
            buildTopicSummaryTree(topics).nodes.map { it.key },
            summaries.value.tree.nodes
                .map { it.key },
        )
        summaries.value
        assertEquals(2, builds)
    }

    @Test fun `one changed file misses only its own entries and those of every node above it`() {
        fun file(
            path: String,
            fingerprint: String = "1",
        ) = ReviewFile(path, "/repo/$path", null, "modified", "patch $path", fingerprint)
        val files = listOf(file("app/a.kt"), file("app/b.kt"), file("lib/c.kt"))

        fun load(next: List<ReviewFile>) = DiffReviewState(cache = cache()).apply { update(ReviewSnapshot(next, emptyList())) }
        val state = load(files)
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        state.assignTopic(state.revision, "app/a.kt", "Core > Auth")
        state.assignTopic(state.revision, "app/b.kt", "Core > Auth")
        state.assignTopic(state.revision, "lib/c.kt", "Docs > Guide")
        state.startTopicSummaries(state.revision)
        fill({ state.topicSummaries }) { state.summarizeTopics(state.revision, it) }

        fun ReviewSummaries.texts() = tree.nodes.mapNotNull { node -> text(node.id)?.let { node.identity to it } }.toMap()

        // Exactly the nodes without the changed file beneath them keep their saved text: never a folder, topic or root above it.
        fun unaffected(summaries: ReviewSummaries) =
            summaries.texts().filterKeys { identity ->
                "app/a.kt" !in
                    summaries.tree.nodes
                        .single { it.identity == identity }
                        .files
            }

        val changed = load(listOf(file("app/a.kt", "2")) + files.drop(1))
        assertEquals(unaffected(state.summaries), changed.summaries.texts())
        assertEquals(setOf("file:app/b.kt", "directory:lib", "file:lib/c.kt"), changed.summaries.texts().keys)
        assertEquals(mapOf("app/b.kt" to "Core > Auth", "lib/c.kt" to "Docs > Guide"), changed.topics.labels)
        assertEquals(unaffected(state.topicSummaries), changed.topicSummaries.texts())
        assertTrue("topic:docs > guide" in changed.topicSummaries.texts())
        assertFalse("topic:core > auth" in changed.topicSummaries.texts())
        assertFalse("topic-root" in changed.topicSummaries.texts())
    }

    @Test fun `regenerate also drops the saved summaries of earlier snapshots`() {
        val state = code()
        fill({ state.summaries }) { state.summarize(state.revision, it) }
        val edited = code(snapshot("fun a() = 2"))
        fill({ edited.summaries }) { edited.summarize(edited.revision, it) }
        edited.clearSummaries()
        assertEquals(0, code(snapshot("fun a() = 2")).summaries.count)
        assertEquals(0, code().summaries.count)
    }

    @Test fun `least recently used clean slots are dropped and read again without losing saved entries`() =
        runBlockingWithTimeout {
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))
            val extra = 3
            try {
                disk.preload("saved")
                disk.results("saved", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["key"] = "text" }
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + extra) { disk.preload("slot $it") }

                assertFalse(disk.isLoaded("slot 0"))
                assertTrue(disk.isLoaded("slot ${ReviewDiskCache.MAX_LOADED_SLOTS + extra - 1}"))
                assertNull(disk.results("slot 0") { it })
                assertEquals("text", disk.results("saved", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["key"] })
            } finally {
                job.cancelAndJoin()
            }
            assertEquals("text", cache().results("saved") { it.getValue(ReviewDiskCache.SUMMARIES)["key"] })
        }

    @Test fun `a slot whose write failed stays loaded and is written by a later flush`() =
        runBlockingWithTimeout {
            val blocker = temp.newFile("blocker").toPath()
            val blocked = blocker.resolve("review-cache")
            val job = SupervisorJob()
            val disk = ReviewDiskCache(blocked, CoroutineScope(job))
            try {
                disk.preload("saved")
                disk.results("saved", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["key"] = "text" }
                delay(300)
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + 3) { disk.preload("slot $it") }
                assertTrue(disk.isLoaded("saved"))

                Files.delete(blocker)
                disk.results("other", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["key"] = "other" }
                awaitTrue {
                    Files.exists(blocked) &&
                        ReviewDiskCache(blocked).results("saved") { it.getValue(ReviewDiskCache.SUMMARIES)["key"] } == "text"
                }
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test fun `slots released by every session are trimmed without another load`() =
        runBlockingWithTimeout {
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))
            try {
                val count = ReviewDiskCache.MAX_LOADED_SLOTS + 3
                val sessions =
                    List(count) {
                        ReviewCacheSession(disk, "code").apply {
                            preload("scope $it")
                            load("scope $it")
                        }
                    }
                assertTrue(sessions.withIndex().all { (i, session) -> session.isLoaded("scope $i") })

                sessions.forEach { it.close() }
                awaitTrue {
                    sessions.withIndex().count { (i, session) ->
                        session.isLoaded("scope $i")
                    } <= ReviewDiskCache.MAX_LOADED_SLOTS
                }
                assertFalse(sessions[0].isLoaded("scope 0"))
            } finally {
                job.cancelAndJoin()
            }
        }

    private suspend fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met in time" }
            delay(20)
        }
    }

    @Test fun `read restores a slot dropped since its preload`() =
        runBlockingWithTimeout {
            cache().results("saved", save = true) { it.getValue(ReviewDiskCache.SUMMARIES)["key"] = "text" }
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))
            try {
                disk.preload("saved")
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + 3) { disk.preload("slot $it") }

                assertFalse(disk.isLoaded("saved"))
                assertEquals("text", disk.read("saved") { it.getValue(ReviewDiskCache.SUMMARIES)["key"] })
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test fun `a preloaded session slot stays loaded until the session loads it`() =
        runBlockingWithTimeout {
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))
            try {
                val session = ReviewCacheSession(disk, "code")
                session.preload("next")
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + 3) { disk.preload("slot $it") }
                assertTrue(session.isLoaded("next"))

                // Loading takes over the pin; preloading another context releases nothing it still needs.
                session.load("next")
                session.preload("later")
                session.load("next")
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + 3) { disk.preload("after-$it") }
                assertTrue(session.isLoaded("next"))
                assertFalse(session.isLoaded("later"))

                session.close()
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + 3) { disk.preload("after-close-$it") }
                assertFalse(session.isLoaded("next"))
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test fun `cancelling a session preload releases its pin`() =
        runBlockingWithTimeout {
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))
            try {
                val session = ReviewCacheSession(disk, "code")
                val cancelled = kotlinx.coroutines.Job().apply { cancel() }
                val preloadJob =
                    CoroutineScope(cancelled).launch(start = CoroutineStart.UNDISPATCHED) {
                        session.preload("cancelled")
                    }
                preloadJob.join()
                assertTrue(preloadJob.isCancelled)

                // Load the slot directly without pinning via session; if the cancelled preload leaked its pin, it will not evict.
                val slot = reviewJson.toJson(listOf("code", null, "cancelled"))
                disk.preload(slot)
                assertTrue(session.isLoaded("cancelled"))
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + 3) { disk.preload("evict-$it") }
                assertFalse(session.isLoaded("cancelled"))
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test fun `pinned slots stay loaded until every session releases them`() =
        runBlockingWithTimeout {
            val job = SupervisorJob()
            val disk = ReviewDiskCache(directory, CoroutineScope(job))
            val extra = 3
            try {
                val first = ReviewCacheSession(disk, "code")
                val second = ReviewCacheSession(disk, "code")
                first.preload("pinned")
                first.load("pinned")
                // Reloading the same context must not increment the pin count twice.
                first.load("pinned")
                second.load("pinned")

                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + extra) { disk.preload("slot $it") }
                assertTrue(first.isLoaded("pinned"))

                // Closing one session leaves the slot pinned by the other.
                first.close()
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + extra) { disk.preload("after-first-$it") }
                assertTrue(second.isLoaded("pinned"))

                // Switching the second session releases the previous slot so later preloads can evict it.
                second.preload("other")
                second.load("other")
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + extra) { disk.preload("after-switch-$it") }
                assertFalse(first.isLoaded("pinned"))
                assertTrue(second.isLoaded("other"))

                // Closing the second session releases "other" too.
                second.close()
                repeat(ReviewDiskCache.MAX_LOADED_SLOTS + extra) { disk.preload("after-close-$it") }
                assertFalse(second.isLoaded("other"))
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test fun `tabs of one scope keep each other's saved results`() {
        val shared = cache()
        val first = CodeReviewState(cache = shared).apply { update(snapshot()) }
        val second = CodeReviewState(cache = shared).apply { update(snapshot()) }
        fill({ first.summaries }) { first.summarize(first.revision, it) }
        second.assignTopic(second.revision, "a.kt", "Application > Values")
        val restored = code()
        assertTrue(restored.summaries.complete)
        assertEquals(mapOf("a.kt" to "Application > Values"), restored.topics.labels)
    }

    @Test fun `stale code and diff tabs persist only the targeted review marks`() {
        for (mode in listOf("code", "diff")) {
            val directory = temp.root.toPath().resolve(mode)
            val shared = ReviewDiskCache(directory)
            val marks = ReviewedMarkStore()
            val codeSnapshot = snapshot().let { it.copy(files = it.files + CodeFile("b.kt", "/repo/b.kt", "fun b() = 2")) }
            val diffSnapshot =
                ReviewSnapshot(
                    listOf("a.kt", "b.kt").map {
                        ReviewFile(it, "/repo/$it", null, "modified", "patch", "hash")
                    },
                    emptyList(),
                )

            fun tab(cache: ReviewDiskCache = shared): Pair<ReviewedFiles, (String, Boolean) -> Unit> =
                if (mode == "code") {
                    val state = CodeReviewState(cache = cache, marks = marks).apply { update(codeSnapshot) }
                    state.reviewed to { path, value ->
                        state.setReviewed(
                            state.summaries.tree.nodes
                                .single { it.path == path },
                            value,
                        )
                    }
                } else {
                    val state = DiffReviewState(cache = cache, marks = marks).apply { update(diffSnapshot) }
                    state.reviewed to { path, value ->
                        state.setReviewed(
                            state.summaries.tree.nodes
                                .single { it.path == path },
                            value,
                        )
                    }
                }
            val sources: List<ReviewSource> = if (mode == "code") codeSnapshot.files else diffSnapshot.files
            val a = ReviewedFiles.key(sources[0])
            val b = ReviewedFiles.key(sources[1])

            fun assertSaved(vararg keys: String) = assertEquals(mode, keys.toSet(), tab(ReviewDiskCache(directory)).first.keys)

            val first = tab().second
            val second = tab().second
            first("a.kt", true)
            second("b.kt", true)
            assertSaved(a, b)

            val stale = tab().second
            first("a.kt", false)
            stale("b.kt", false)
            assertSaved()

            // Explicit marks still apply when a stale tab already considers the file reviewed.
            stale("a.kt", true)
            assertSaved(a)
            // Explicit unmarks still apply when this tab already considers the file unreviewed.
            first("a.kt", false)
            assertSaved()
        }
    }
}
