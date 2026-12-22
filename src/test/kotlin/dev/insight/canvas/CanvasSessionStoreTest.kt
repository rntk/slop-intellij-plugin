package dev.insight.canvas

import dev.insight.agent.ChatRole
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CanvasSessionStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val directory: Path get() = folder.root.toPath().resolve("canvas-sessions")

    private fun session(
        id: String,
        root: String,
        updated: Long,
    ): CanvasSession {
        val symbol =
            CanvasCard(
                "a1",
                CANVAS_ROOT,
                CardKind.SYMBOL,
                CardAnchor(3, 7, 1),
                SymbolRef("src/Store.kt", "save", "FUNCTION", "Store", 40, 3),
                "src/Store.kt",
                3,
                "fun save() {\n  write()\n}",
                summary = "Saves.",
                folded = setOf(CardSection.SOURCE, CardSection.META),
                chats =
                    listOf(
                        CanvasChat(
                            messages =
                                listOf(
                                    SavedMessage(ChatRole.USER, "why?"),
                                    SavedMessage(ChatRole.ASSISTANT, "Because.", model = "Fast"),
                                ),
                            draft = "and",
                        ),
                    ),
            )
        val selection =
            CanvasCard(
                "a2",
                "a1",
                CardKind.SELECTION,
                CardAnchor(13, 20, 4),
                null,
                "src/Store.kt",
                4,
                "  write()",
                textTruncated = true,
                summaryError = "The summary failed: timeout",
                wholeFile = true,
                openedBy = CardOpenedBy.LLM,
                usages = CardUsages("save", listOf(CardUsageSite(4, true, "run()"), CardUsageSite(9, false, "Store"))),
            )
        return CanvasSession(id, root, "Main", 1, updated, listOf(canvasRootCard(root), symbol, selection), CanvasView(1.25, -40, 300))
    }

    @Test
    fun `sessions round trip and are listed newest first`() {
        val store = CanvasSessionStore(directory)
        val old = session("old", "src/Main.kt", 10)
        val new = session("new", "src/Main.kt", 20)
        val other = session("other", "src/Other.kt", 30)
        listOf(old, new, other).forEach { assertTrue(store.save(it)) }
        assertEquals(old, store.load("old"))
        assertEquals(listOf("other", "new", "old"), store.list().map { it.id })
        assertEquals(
            listOf(CanvasSessionEntry("new", "src/Main.kt", "Main", 20, 2), CanvasSessionEntry("old", "src/Main.kt", "Main", 10, 2)),
            store.list("src/Main.kt"),
        )
        assertFalse(Files.exists(directory.resolve(".gitignore")))
        assertEquals(CanvasSessionStore.DeleteResult.DELETED, store.delete("old"))
        assertEquals(CanvasSessionStore.DeleteResult.NOT_FOUND, store.delete("old"))
        assertEquals(CanvasSessionStore.DeleteResult.DELETED, store.delete("other"))
        assertEquals(CanvasSessionStore.DeleteResult.NOT_FOUND, store.delete("other"))
        assertEquals(CanvasSessionStore.DeleteResult.FAILED, store.delete("../escape"))
        assertNull(store.load("old"))
        assertTrue(Files.list(directory).use { files -> files.noneMatch { it.fileName.toString().endsWith(".tmp") } })
    }

    @Test
    fun `listing reads again only the files that changed`() {
        val store = CanvasSessionStore(directory)
        store.save(session("kept", "src/Main.kt", 10))
        store.save(session("saved", "src/Main.kt", 20))
        assertEquals(listOf("saved", "kept"), store.list().map { it.id })

        // Same file, size and time: the cached entry stands, so the file was not parsed again.
        val kept = directory.resolve("kept.json")
        val modified = Files.getLastModifiedTime(kept)
        Files.writeString(kept, "x".repeat(Files.size(kept).toInt()))
        Files.setLastModifiedTime(kept, modified)
        store.save(session("saved", "src/Main.kt", 5))
        assertEquals(
            listOf(CanvasSessionEntry("kept", "src/Main.kt", "Main", 10, 2), CanvasSessionEntry("saved", "src/Main.kt", "Main", 5, 2)),
            store.list(),
        )

        store.delete("saved")
        assertEquals(listOf("kept"), store.list().map { it.id })
    }

    @Test
    fun `damaged, foreign and newer files are skipped without failing`() {
        val store = CanvasSessionStore(directory)
        store.save(session("good", "src/Main.kt", 5))
        Files.writeString(directory.resolve("broken.json"), "{not json")
        Files.writeString(directory.resolve("future.json"), """{"version":99,"session":{"id":"future","rootPath":"x"}}""")
        Files.writeString(directory.resolve("empty.json"), """{"version":1,"session":{}}""")
        assertEquals(listOf("good"), store.list().map { it.id })
        assertNull(store.load("broken"))
        assertNull(store.load("future"))
        assertNull(store.load("../escape"))
        assertFalse(store.save(session("../escape", "x", 1)))
        assertTrue(CanvasSessionStore(folder.root.toPath().resolve("missing")).list().isEmpty())
    }

    @Test
    fun `missing fields take defaults and orphans and unknown values are dropped`() {
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve("lean.json"),
            """
            {"version":1,"session":{"id":"lean","rootPath":"src/A.kt","cards":[
              {"id":"c1","kind":"SELECTION","text":"x","folded":["SOURCE","BOGUS"],"messages":[{"role":"USER","text":"q"},{"role":"ROBOT","text":"r"}]},
              {"id":"c2","parentId":"gone","kind":"SELECTION"},
              {"id":"c3","kind":"SYMBOL"},
              {"id":"c4","kind":"SHAPE"}
            ]}}
            """.trimIndent(),
        )
        val session = CanvasSessionStore(directory).load("lean")!!
        assertEquals("A.kt", session.title)
        assertEquals(CanvasView(), session.view)
        val card = session.cards.drop(1).single()
        assertEquals(CardOpenedBy.USER, card.openedBy)
        assertEquals(
            "Cards opened from the root had no parent before the root was a card",
            CanvasCard(
                "c1",
                CANVAS_ROOT,
                CardKind.SELECTION,
                CardAnchor(0, 0, 0),
                null,
                "",
                0,
                "x",
                folded = setOf(CardSection.SOURCE),
                chats = listOf(CanvasChat(messages = listOf(SavedMessage(ChatRole.USER, "q")))),
            ),
            card,
        )
        assertEquals(listOf(CanvasSessionEntry("lean", "src/A.kt", "A.kt", 0, 1)), CanvasSessionStore(directory).list())
    }

    @Test
    fun `listing counts the same cards loading keeps and skips damaged sessions`() {
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve("mixed.json"),
            """
            {"session":{"title":null,"cards":[
              {"id":"root","kind":"ROOT","text":"skipped"},
              {"id":"s1","kind":"SYMBOL","symbol":{"filePath":"a.kt","name":"f"},"chats":[{"id":"x","messages":[]}]},
              {"id":"s2","parentId":"s1","kind":"SELECTION","text":"long text"},
              {"id":"s3","parentId":"s2","kind":"SYMBOL","symbol":{"filePath":"a.kt"}},
              {"id":"s4","parentId":"s3","kind":"SELECTION"},
              null
            ],"id":"mixed","rootPath":"src/B.kt","created":7},"version":2}
            """.trimIndent(),
        )
        Files.writeString(directory.resolve("noroot.json"), """{"version":2,"session":{"id":"noroot","cards":[]}}""")
        Files.writeString(directory.resolve("nullsession.json"), """{"version":2,"session":null}""")
        val store = CanvasSessionStore(directory)
        val loaded = store.load("mixed")!!
        assertEquals(listOf("root", "s1", "s2"), loaded.cards.map { it.id })
        assertEquals(listOf(CanvasSessionEntry("mixed", "src/B.kt", "B.kt", 7, 2)), store.list())
    }

    @Test
    fun `only the most recently saved session keeps cached card encodings`() {
        val store = CanvasSessionStore(directory)
        val first = session("first", "src/Main.kt", 10)
        val second = session("second", "src/Main.kt", 20)
        assertTrue(store.save(first))
        assertTrue(store.save(second))
        assertEquals(first.cards.size + second.cards.size, store.cardEncodeCount)
        assertTrue(store.save(second.copy(updated = 21)))
        assertEquals(first.cards.size + second.cards.size, store.cardEncodeCount)
        // Switching back re-encodes the first session: its cards were released when the second one was saved.
        assertTrue(store.save(first.copy(updated = 11)))
        assertEquals(first.cards.size * 2 + second.cards.size, store.cardEncodeCount)
    }

    @Test
    fun `unknown opening attribution falls back without dropping the card`() {
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve("origin.json"),
            """
            {"version":1,"session":{"id":"origin","rootPath":"src/A.kt","cards":[
              {"id":"c1","kind":"SELECTION","text":"x","openedBy":"FUTURE"},
              {"id":"c2","kind":"SELECTION","text":"y","openedBy":"LLM"}
            ]}}
            """.trimIndent(),
        )
        val session = CanvasSessionStore(directory).load("origin")!!
        assertEquals(listOf(CardOpenedBy.USER, CardOpenedBy.LLM), session.cards.drop(1).map { it.openedBy })
    }

    @Test
    fun `multiple chats and the selected tab round trip`() {
        val store = CanvasSessionStore(directory)
        val initial = session("tabs", "src/Main.kt", 10)
        val model = CanvasSessionModel(initial)
        val card = initial.card("a1")!!
        val chat = model.addChat(card.id)!!
        model.setDraft(card.id, "separate draft")
        model.setMessages(card.id, listOf(SavedMessage(ChatRole.USER, "another topic")))
        assertTrue(store.save(model.session))
        val loaded = store.load("tabs")!!
        assertEquals(model.session, loaded)
        assertEquals(chat.id, loaded.card("a1")!!.activeChatId)
        assertEquals(
            "and",
            loaded
                .card("a1")!!
                .chats
                .first()
                .draft,
        )
        assertEquals("separate draft", loaded.card("a1")!!.draft)
    }

    @Test
    fun `gap summaries of cards and the root file round trip, and damaged ones are dropped`() {
        val store = CanvasSessionStore(directory)
        val model = CanvasSessionModel(session("gaps", "src/Main.kt", 10))
        model.addGapSummary(CANVAS_ROOT, GapSummary(0, 2, 11, "Imports."))
        model.addGapSummary("a1", GapSummary(4, 4, -7, "Writes it."))
        assertTrue(store.save(model.session))
        assertEquals(model.session, store.load("gaps"))
        assertTrue(
            "Cards without gap summaries store none",
            !Files.readString(directory.resolve("gaps.json")).contains("\"gapSummaries\":[]"),
        )

        Files.writeString(
            directory.resolve("damaged.json"),
            """{"version":1,"session":{"id":"damaged","rootPath":"src/A.kt",
            "root":{"chats":[{"id":"chat-1","title":"Chat 1"}],"activeChatId":"chat-1","gapSummaries":[
              {"first":3,"last":1,"hash":1,"text":"backwards"},{"first":0,"last":0,"text":"no hash"},
              {"first":0,"last":0,"hash":1,"text":" "},{"first":5,"last":6,"hash":2,"text":"kept"}]}}}""",
        )
        assertEquals(listOf(GapSummary(5, 6, 2, "kept")), store.load("damaged")!!.root.gapSummaries)
    }

    @Test
    fun `the root file's chats round trip, and older sessions start with one empty chat`() {
        val store = CanvasSessionStore(directory)
        val model = CanvasSessionModel(session("root", "src/Main.kt", 10))
        model.setMessages(CANVAS_ROOT, listOf(SavedMessage(ChatRole.USER, "what is this file?")))
        val chat = model.addChat(CANVAS_ROOT)!!
        model.setDraft(CANVAS_ROOT, "and then")
        model.setFolded(CANVAS_ROOT, CardSection.INPUT, true)
        assertTrue(store.save(model.session))
        val loaded = store.load("root")!!
        assertEquals(model.session, loaded)
        assertEquals(chat.id, loaded.root.activeChatId)
        assertEquals(
            "what is this file?",
            loaded.root.chats
                .first()
                .messages
                .single()
                .text,
        )

        Files.writeString(directory.resolve("older.json"), """{"version":1,"session":{"id":"older","rootPath":"src/A.kt"}}""")
        assertEquals(canvasRootCard("src/A.kt"), store.load("older")!!.root)
    }

    @Test
    fun `sessions saved with a separate root state migrate into a root card and save in the unified form`() {
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve("legacy.json"),
            """
            {"version":1,"session":{"id":"legacy","rootPath":"src","title":"src","created":1,"updated":2,"directoryInitialized":true,
              "root":{"chats":[{"id":"chat-1","title":"Chat 1","messages":[{"role":"USER","text":"what is here?"}]},{"id":"c9","title":"Chat 2"}],
                "activeChatId":"c9","folded":["SUMMARY"],"summary":"The sources.","gapSummaries":[{"first":0,"last":1,"hash":3,"text":"Lists."}]},
              "cards":[
                {"id":"seed","kind":"SYMBOL","symbol":{"filePath":"src/A.kt","name":"A.kt","kind":"FILE"},"filePath":"src/A.kt","text":"class A",
                  "wholeFile":true,"openedBy":"DIRECTORY"},
                {"id":"pick","kind":"SELECTION","start":2,"end":5,"line":1,"filePath":"src/A.kt","text":"A"},
                {"id":"deep","parentId":"seed","kind":"SELECTION","filePath":"src/A.kt","text":"class"}
              ]}}
            """.trimIndent(),
        )
        val store = CanvasSessionStore(directory)
        val session = store.load("legacy")!!
        val root = session.root
        assertEquals(CardKind.ROOT, root.kind)
        assertEquals("directory", session.rootKind)
        assertEquals(listOf("chat-1", "c9"), root.chats.map { it.id })
        assertEquals("c9", root.activeChatId)
        assertEquals(
            "what is here?",
            root.chats
                .first()
                .messages
                .single()
                .text,
        )
        assertEquals(setOf(CardSection.SUMMARY), root.folded)
        assertEquals("The sources.", root.summary)
        assertEquals(listOf(GapSummary(0, 1, 3, "Lists.")), root.gapSummaries)
        assertEquals(listOf(CANVAS_ROOT, "seed", "pick", "deep"), session.cards.map { it.id })
        assertEquals(listOf(null, CANVAS_ROOT, CANVAS_ROOT, "seed"), session.cards.map { it.parentId })
        assertTrue("A directory's starting file stays a seed", session.card("seed")!!.isDirectorySeed)
        assertEquals(listOf(CanvasSessionEntry("legacy", "src", "src", 2, 3)), store.list())

        assertTrue(store.save(session))
        val saved = Files.readString(directory.resolve("legacy.json"))
        assertTrue(saved, saved.startsWith("{\"version\":2,"))
        assertFalse("The root state lives in the root card", saved.contains("\"root\":"))
        assertEquals(session, store.load("legacy"))
    }

    @Test
    fun `the root card keeps no snapshot of the root file`() {
        val store = CanvasSessionStore(directory)
        val session =
            session("bare", "src/Main.kt", 10).let {
                it.copy(
                    cards =
                        listOf(it.root.copy(text = "fun main() {}")) + it.cards.drop(1),
                )
            }
        assertTrue(store.save(session))
        assertFalse(Files.readString(directory.resolve("bare.json")).contains("fun main() {}"))
        assertEquals("", store.load("bare")!!.root.text)
    }

    @Test
    fun `autosave saves when its context starts the worker immediately`() =
        runBlockingWithTimeout {
            val store = CanvasSessionStore(directory)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val autosave =
                    CanvasSessionAutosave(store, scope, context = Dispatchers.Unconfined, debounceFor = { ms ->
                        if (ms > 1_000) awaitCancellation()
                    })
                autosave.request(session("s", "a", 1))
                assertFalse(autosave.dirty)
                assertEquals(1L, store.load("s")!!.updated)

                autosave.request(session("s", "a", 2), deferred = true)
                assertTrue(autosave.dirty)
                autosave.request(session("s", "a", 3))
                assertFalse(autosave.dirty)
                assertEquals(3L, store.load("s")!!.updated)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `autosave writes only the latest requested state, once`() =
        runBlockingWithTimeout {
            val store = CanvasSessionStore(directory)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gate = CompletableDeferred<Unit>()
                val autosave = CanvasSessionAutosave(store, scope, debounce = { gate.await() })
                autosave.request(session("s", "a", 1))
                autosave.request(session("s", "a", 2))
                autosave.request(session("s", "a", 3))
                assertTrue(autosave.dirty)
                gate.complete(Unit)
                autosave.join()
                assertFalse(autosave.dirty)
                assertEquals(3L, store.load("s")!!.updated)
                autosave.request(session("s", "a", 4))
                autosave.flush()
                assertEquals(4L, store.load("s")!!.updated)
                autosave.join()
                assertEquals(4L, store.load("s")!!.updated)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `an edit requested during a write is saved without another request`() =
        runBlockingWithTimeout {
            val store = CanvasSessionStore(directory)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val written = CopyOnWriteArrayList<Long>()
                val autosave =
                    CanvasSessionAutosave(store, scope, saver = { session ->
                        written += session.updated
                        if (session.updated == 1L) {
                            entered.countDown()
                            assertTrue(release.await(10, TimeUnit.SECONDS))
                        }
                        store.save(session)
                    }, debounce = {})
                autosave.request(session("s", "a", 1))
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                autosave.request(session("s", "a", 2))
                assertTrue(autosave.dirty)
                release.countDown()
                autosave.join()
                assertFalse(autosave.dirty)
                assertEquals(listOf(1L, 2L), written.toList())
                assertEquals(2L, store.load("s")!!.updated)
                // The worker retired, so a later request schedules a new one.
                autosave.request(session("s", "a", 3))
                autosave.join()
                assertEquals(listOf(1L, 2L, 3L), written.toList())
                assertEquals(3L, store.load("s")!!.updated)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a request during a flushAsync write is saved after it`() =
        runBlockingWithTimeout {
            val store = CanvasSessionStore(directory)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val gate = CompletableDeferred<Unit>()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val written = CopyOnWriteArrayList<Long>()
                val autosave =
                    CanvasSessionAutosave(store, scope, saver = { session ->
                        written += session.updated
                        if (session.updated == 1L) {
                            entered.countDown()
                            assertTrue(release.await(10, TimeUnit.SECONDS))
                        }
                        store.save(session)
                    }, debounce = { gate.await() })
                autosave.request(session("s", "a", 1), deferred = true)
                val flushJob = autosave.flushAsync(scope)!!
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                autosave.request(session("s", "a", 2))
                release.countDown()
                gate.complete(Unit)
                flushJob.join()
                autosave.join()
                assertFalse(autosave.dirty)
                assertEquals(listOf(1L, 2L), written.toList())
                assertEquals(2L, store.load("s")!!.updated)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `flushAsync persists pending state on target scope even after autosave scope is cancelled`() =
        runBlockingWithTimeout {
            val store = CanvasSessionStore(directory)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val targetScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val autosave = CanvasSessionAutosave(store, scope, delayMs = 60_000)
                assertNull(autosave.flushAsync(targetScope))
                autosave.request(session("s", "a", 1))
                autosave.request(session("s", "a", 2))
                val flushJob = autosave.flushAsync(targetScope)!!
                scope.cancel()
                flushJob.join()
                assertFalse(autosave.dirty)
                assertEquals(2L, store.load("s")!!.updated)
            } finally {
                scope.cancel()
                targetScope.cancel()
            }
        }

    @Test
    fun `card sizes round trip, each dimension optional, and older cards have none`() {
        val store = CanvasSessionStore(directory)
        val base = session("sized", "src/Main.kt", 10)
        val sized =
            base.copy(
                cards =
                    listOf(base.root.copy(size = CardSize(width = 700))) +
                        base.cards[1].copy(size = CardSize(640, 900)) + base.cards[2].copy(size = CardSize(height = 300)),
            )
        assertTrue(store.save(sized))
        val loaded = store.load("sized")!!
        assertEquals(sized, loaded)
        assertEquals(listOf(CardSize(width = 700), CardSize(640, 900), CardSize(height = 300)), loaded.cards.map { it.size })
        Files.writeString(
            directory.resolve("lean.json"),
            """
            {"version":2,"session":{"id":"lean","rootPath":"src/A.kt","cards":[
              {"id":"root","kind":"ROOT","filePath":"src/A.kt"},
              {"id":"a","parentId":"root","kind":"SELECTION","filePath":"src/A.kt","text":"x"},
              {"id":"b","parentId":"root","kind":"SELECTION","filePath":"src/A.kt","text":"y","width":10,"height":99999}]}}
            """.trimIndent(),
        )
        val lean = store.load("lean")!!
        assertEquals(listOf(null, null, CardSize(CARD_MIN_WIDTH, CARD_MAX_HEIGHT)), lean.cards.map { it.size })
    }

    @Test
    fun `directoryCursor round-trips for initialized directories and is omitted when null`() {
        val store = CanvasSessionStore(directory)
        val base = session("dircur", "src", 10)
        val withCursor =
            base.copy(
                cards = listOf(canvasRootCard("src", directory = true)) + base.cards.drop(1),
                directoryInitialized = true,
                directoryCursor = "src/M.kt",
            )
        assertTrue(store.save(withCursor))
        val loaded = store.load("dircur")!!
        assertEquals("src/M.kt", loaded.directoryCursor)
        assertEquals(withCursor, loaded)

        val cleared = withCursor.copy(directoryCursor = null)
        assertTrue(store.save(cleared))
        assertFalse(Files.readString(directory.resolve("dircur.json")).contains("directoryCursor"))
        assertNull(store.load("dircur")!!.directoryCursor)
    }

    @Test
    fun `pendingFiles round trip with parentPath and offset, and invalid or duplicate entries are cleaned`() {
        val store = CanvasSessionStore(directory)
        val base = session("pending", "src/Main.kt", 10)
        val withPending =
            base.copy(
                pendingFiles =
                    listOf(
                        CanvasPendingFile("src/A.kt"),
                        CanvasPendingFile("src/B.kt", "src/A.kt", 42),
                    ),
            )
        assertTrue(store.save(withPending))
        assertEquals(withPending, store.load("pending"))
        assertFalse("Zero offset is omitted when encoded", Files.readString(directory.resolve("pending.json")).contains("\"offset\":0"))

        val cleared = withPending.copy(pendingFiles = emptyList())
        assertTrue(store.save(cleared))
        assertFalse(Files.readString(directory.resolve("pending.json")).contains("pendingFiles"))
        assertTrue(store.load("pending")!!.pendingFiles.isEmpty())

        Files.writeString(
            directory.resolve("dirty-pending.json"),
            """
            {"version":2,"session":{"id":"dirty-pending","rootPath":"src/Main.kt","cards":[{"id":"root","kind":"ROOT","filePath":"src/Main.kt"}],
              "pendingFiles":[
                {"filePath":"  ","parentPath":"src/Main.kt"},
                {"filePath":"src/A.kt","parentPath":"","offset":-5},
                {"filePath":"src/A.kt","parentPath":"src/Other.kt","offset":9},
                {"filePath":"src/B.kt","parentPath":"src/A.kt","offset":12}
              ]}}
            """.trimIndent(),
        )
        assertEquals(
            listOf(CanvasPendingFile("src/A.kt", null, 0), CanvasPendingFile("src/B.kt", "src/A.kt", 12)),
            store.load("dirty-pending")!!.pendingFiles,
        )
    }

    @Test
    fun `legacy project sessions migrate once into the new directory without resurrecting deleted sessions`() {
        val emptyLegacy = folder.root.toPath().resolve("empty-legacy")
        Files.createDirectories(emptyLegacy)
        val missingLegacy = folder.root.toPath().resolve("missing-legacy")
        val targetFromEmpty = folder.root.toPath().resolve("target-empty")
        val targetFromMissing = folder.root.toPath().resolve("target-missing")
        assertTrue(CanvasSessionStore(targetFromEmpty, emptyLegacy).list().isEmpty())
        assertTrue(CanvasSessionStore(targetFromMissing, missingLegacy).list().isEmpty())
        assertFalse(Files.exists(targetFromEmpty))
        assertFalse(Files.exists(targetFromMissing))

        val legacyDir = folder.root.toPath().resolve("legacy-sessions")
        CanvasSessionStore(legacyDir).apply {
            save(session("keep", "src/Main.kt", 10))
            save(session("drop", "src/Main.kt", 20))
        }
        Files.writeString(legacyDir.resolve(".gitignore"), "*\n")
        Files.writeString(legacyDir.resolve("notes.txt"), "ignored")

        val migratedDir = folder.root.toPath().resolve("system-sessions")
        val migratedStore = CanvasSessionStore(migratedDir, legacyDir)
        assertEquals(listOf("drop", "keep"), migratedStore.list().map { it.id })
        assertTrue(Files.exists(migratedDir.resolve("keep.json")))
        assertTrue(Files.exists(migratedDir.resolve("drop.json")))
        assertFalse(Files.exists(migratedDir.resolve(".gitignore")))
        assertFalse(Files.exists(migratedDir.resolve("notes.txt")))

        assertEquals(CanvasSessionStore.DeleteResult.DELETED, migratedStore.delete("drop"))
        val reopenedStore = CanvasSessionStore(migratedDir, legacyDir)
        assertEquals(listOf("keep"), reopenedStore.list().map { it.id })
        assertNull(reopenedStore.load("drop"))
    }

    @Test
    fun `the assistant chat round trips, is left out while empty, and older files load without it`() {
        val store = CanvasSessionStore(directory)
        val empty = session("quiet", "src/Main.kt", 10)
        assertTrue(store.save(empty))
        assertFalse(Files.readString(directory.resolve("quiet.json")).contains("\"assistant\""))
        assertEquals(CANVAS_ASSISTANT_CHAT, store.load("quiet")!!.assistant)

        val chat = CANVAS_ASSISTANT_CHAT.copy(messages = listOf(SavedMessage(ChatRole.ASSISTANT, "In run.", "Fast")), draft = "next")
        val talked = session("talked", "src/Main.kt", 20).copy(assistant = chat)
        assertTrue(store.save(talked))
        assertEquals(talked, store.load("talked"))
        assertTrue(Files.readString(directory.resolve("talked.json")).startsWith("{\"version\":2,"))

        Files.writeString(
            directory.resolve("before.json"),
            """{"version":2,"session":{"id":"before","rootPath":"src/A.kt","cards":[{"id":"root","kind":"ROOT","filePath":"src/A.kt"}]}}""",
        )
        assertEquals(CANVAS_ASSISTANT_CHAT, store.load("before")!!.assistant)
    }

    @Test
    fun `resaving caches unchanged card encodings and round trips all fields`() {
        val store = CanvasSessionStore(directory)
        val base = session("cached", "src/Main.kt", 10)
        val withAttachment =
            base.copy(
                cards =
                    base.cards +
                        CanvasCard(
                            "img",
                            CANVAS_ROOT,
                            CardKind.ATTACHMENT,
                            CardAnchor(0, 0, 0),
                            null,
                            "diagram.png",
                            0,
                            "",
                            attachment = CanvasAttachment("image/png", 12, "aGVsbG8="),
                        ),
                pendingFiles = listOf(CanvasPendingFile("src/Next.kt", "src/Main.kt", 4, 2)),
            )
        assertTrue(store.save(withAttachment))
        assertEquals(withAttachment.cards.size, store.cardEncodeCount)
        assertEquals(withAttachment, store.load("cached"))

        // Changing only the view reuses every card's cached JSON encoding.
        val panned = withAttachment.copy(view = CanvasView(2.0, 100, -50), updated = 20)
        assertTrue(store.save(panned))
        assertEquals(withAttachment.cards.size, store.cardEncodeCount)
        assertEquals(panned, store.load("cached"))

        // Editing one card re-encodes only that card.
        val updatedCard = panned.cards[1].copy(summary = "Updated summary.")
        val edited = panned.copy(cards = listOf(panned.cards[0], updatedCard) + panned.cards.drop(2), updated = 30)
        assertTrue(store.save(edited))
        assertEquals(withAttachment.cards.size + 1, store.cardEncodeCount)
        assertEquals(edited, store.load("cached"))

        // Deleting forgets the cache so saving the same instance again re-encodes every card.
        assertEquals(CanvasSessionStore.DeleteResult.DELETED, store.delete("cached"))
        assertTrue(store.save(edited))
        assertEquals(withAttachment.cards.size * 2 + 1, store.cardEncodeCount)
    }

    @Test
    fun `large pictures are re-encoded on each save instead of cached`() {
        val store = CanvasSessionStore(directory)
        val base = session("large", "src/Main.kt", 10)
        val picture = "A".repeat(CanvasSessionStore.MAX_CACHED_IMAGE_CHARS + 4)
        val withPicture =
            base.copy(
                cards =
                    base.cards +
                        CanvasCard(
                            "img",
                            CANVAS_ROOT,
                            CardKind.ATTACHMENT,
                            CardAnchor(0, 0, 0),
                            null,
                            "photo.png",
                            0,
                            "",
                            attachment = CanvasAttachment("image/png", 12, picture),
                        ),
            )
        assertTrue(store.save(withPicture))
        assertEquals(withPicture.cards.size, store.cardEncodeCount)

        // Only the picture card is encoded again; the others come from the cache.
        assertTrue(store.save(withPicture.copy(updated = 20)))
        assertEquals(withPicture.cards.size + 1, store.cardEncodeCount)
        assertEquals(
            picture,
            store
                .load("large")!!
                .cards
                .last()
                .attachment!!
                .imageBase64,
        )
    }

    @Test
    fun `autosave defers low priority changes and upgrades when an urgent change arrives`() =
        runBlockingWithTimeout {
            val store = CanvasSessionStore(directory)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val delays = CopyOnWriteArrayList<Long>()
                val deferredStarted = CountDownLatch(1)
                val deferredGate = CompletableDeferred<Unit>()
                val urgentGate = CompletableDeferred<Unit>()
                val autosave =
                    CanvasSessionAutosave(
                        store,
                        scope,
                        delayMs = 1_000,
                        deferredDelayMs = 10_000,
                        debounceFor = { ms ->
                            delays += ms
                            if (ms == 10_000L) {
                                deferredStarted.countDown()
                                deferredGate.await()
                            } else {
                                urgentGate.await()
                            }
                        },
                    )
                autosave.request(session("d", "a", 1), deferred = true)
                assertTrue(deferredStarted.await(10, TimeUnit.SECONDS))
                assertEquals(listOf(10_000L), delays.toList())

                // A non-deferred request cancels the deferred wait and schedules at delayMs.
                autosave.request(session("d", "a", 2), deferred = false)
                urgentGate.complete(Unit)
                autosave.join()
                assertEquals(listOf(10_000L, 1_000L), delays.toList())
                assertFalse(autosave.dirty)
                assertEquals(2L, store.load("d")!!.updated)

                // flush persists a deferred save immediately.
                val flushAutosave = CanvasSessionAutosave(store, scope, delayMs = 60_000, deferredDelayMs = 120_000)
                flushAutosave.request(session("d", "a", 3), deferred = true)
                assertTrue(flushAutosave.dirty)
                flushAutosave.flush()
                assertFalse(flushAutosave.dirty)
                assertEquals(3L, store.load("d")!!.updated)
            } finally {
                scope.cancel()
            }
        }
}
