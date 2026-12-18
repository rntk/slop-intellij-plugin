package dev.insight.canvas

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatTool
import dev.insight.agent.SEARCH_TOOLS
import dev.insight.agent.ToolInputException
import dev.insight.agent.ToolSet
import dev.insight.callgraph.CallerLookup
import dev.insight.callgraph.CallerSite
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasToolsTest {
    private val rootText =
        """
        fun main() {
            val app = App()
            app.run()
            log("done")
        }
        """.trimIndent()

    private fun at(
        text: String,
        word: String,
        line: Int,
    ): IntRange {
        val start = text.split('\n').take(line - 1).sumOf { it.length + 1 } + text.split('\n')[line - 1].indexOf(word)
        return start until start + word.length
    }

    private val targets =
        listOf(
            CanvasTarget(1, "App", "App · class · src/App.kt:1", "src/App.kt", 1),
            CanvasTarget(2, "run()", "run() · function in App · src/App.kt:2", "src/App.kt", 2),
            CanvasTarget(3, "log(String)", "log(String) · function · src/Log.kt:1", "src/Log.kt", 1),
            CanvasTarget(4, "log(Int)", "log(Int) · function · src/Log.kt:2", "src/Log.kt", 2),
            CanvasTarget(5, "save()", "save() · function in Store · src/Store.kt:4", "src/Store.kt", 4),
        ).associateBy { it.id }

    private val texts =
        mapOf(
            1 to (0 to "class App {\n    fun run() { store.save() }\n}"),
            2 to (1 to "    fun run() { store.save() }"),
            3 to (0 to "fun log(s: String) {}"),
            4 to (1 to "fun log(i: Int) {}"),
            5 to (3 to "    fun save() {}"),
        )

    private inner class FakeCanvas : CanvasActions {
        val model =
            CanvasSessionModel(
                CanvasSession.new("src/Main.kt", now = 0),
                clock = { 0 },
                ids = generateSequence(1) { it + 1 }.map { "c$it" }.iterator()::next,
            )
        val sources =
            mutableMapOf<String, CanvasSource>(
                CANVAS_ROOT to
                    CanvasSource(
                        rootText,
                        listOf(
                            CanvasLink(at(rootText, "App", 2), listOf(1), reference = true),
                            CanvasLink(at(rootText, "run", 3), listOf(2)),
                            CanvasLink(at(rootText, "log", 4), listOf(3, 4)),
                        ),
                        0,
                        "src/Main.kt",
                        null,
                    ),
            )
        val shown = mutableListOf<String>()

        override val session get() = model.session

        override fun source(cardId: String) = sources[cardId]

        override fun target(id: Int) = targets[id]

        override suspend fun declarations(
            path: String,
            name: String,
        ) = targets.values.filter { it.path == path && it.name.substringBefore('(') == name }

        override suspend fun findUsages(target: Int): CanvasUsageSearch {
            val info = targets.getValue(target)
            val usages =
                if (target == 5) {
                    listOf(
                        CanvasUsage(
                            2,
                            "run()",
                            targets.getValue(2).label,
                            "/project/src/App.kt",
                            "src/App.kt",
                            18,
                            2,
                            dev.insight.graph.RelationKind.CALL,
                        ),
                    )
                } else {
                    emptyList()
                }
            return CanvasUsageSearch(target, info.name, usages, false)
        }

        override suspend fun openSymbol(
            parentId: String,
            start: Int,
            end: Int,
            target: Int,
        ): CanvasCard {
            val parent = sources.getValue(parentId)
            val info = targets.getValue(target)
            val (line, text) = texts.getValue(target)
            val ref = SymbolRef(info.path!!, info.name, "FUNCTION", offset = target)
            val anchor = cardAnchor(parent.text, start, end, parent.firstLine)
            model.findOpen(parentId, CardKind.SYMBOL, anchor, ref)?.let {
                shown += it.id
                return it
            }
            return model.open(parentId, CardKind.SYMBOL, anchor, info.path, line, text, ref).also {
                // run() calls save(), so a chain can continue from its card.
                val links = if (target == 2) listOf(CanvasLink(at(text, "save", 1), listOf(5))) else emptyList()
                sources[it.id] = CanvasSource(text, links, line, info.path, null, target)
                shown += it.id
            }
        }

        override suspend fun openSelection(
            parentId: String,
            start: Int,
            end: Int,
        ): CanvasCard {
            val parent = sources.getValue(parentId)
            val anchor = cardAnchor(parent.text, start, end, parent.firstLine)
            return model.open(parentId, CardKind.SELECTION, anchor, parent.path, anchor.line, parent.text.substring(start, end)).also {
                sources[it.id] = CanvasSource(it.text, emptyList(), it.firstLine, it.filePath, null)
            }
        }

        override suspend fun openFile(
            parentId: String,
            start: Int,
            end: Int,
            path: String,
        ): CanvasCard {
            if (path != "src/Log.kt") throw ToolInputException("No project file or directory at '$path'.")
            val parent = sources.getValue(parentId)
            val text = "fun log(s: String) {}\nfun log(i: Int) {}"
            return model
                .open(
                    parentId,
                    CardKind.SYMBOL,
                    cardAnchor(parent.text, start, end, parent.firstLine),
                    path,
                    0,
                    text,
                    SymbolRef(path, "Log.kt", "FILE"),
                    wholeFile = true,
                ).also { sources[it.id] = CanvasSource(text, emptyList(), 0, path, null) }
        }

        override suspend fun show(cardId: String) {
            shown += cardId
        }

        val focused = mutableListOf<Pair<String, Int?>>()
        val asked = mutableListOf<Pair<String, String>>()

        override suspend fun focus(
            cardId: String,
            line: Int?,
        ) {
            focused += cardId to line
        }

        override suspend fun askCard(
            cardId: String,
            request: String,
        ): String {
            asked += cardId to request
            return "Answer of $cardId: $request"
        }

        override var graph: CanvasGraph? = null
    }

    /** A graph whose callers are [callers]; other queries are unused. */
    private class FakeGraph(
        val callers: Map<Int, CallerLookup> = emptyMap(),
    ) : CanvasGraph {
        val searched = mutableListOf<Int>()

        override fun findSymbols(
            query: String,
            kind: dev.insight.graph.SymbolKind?,
            limit: Int,
        ) = "find $query"

        override suspend fun inspect(id: Int) = "inspect $id"

        override fun callPaths(
            from: Int?,
            roots: List<Int>,
            target: Int,
            maxDepth: Int,
        ) = "paths"

        override suspend fun callers(id: Int): CallerLookup = callers[id].also { searched += id } ?: CallerLookup(emptyList())
    }

    private fun args(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    private fun List<ChatTool>.call(
        name: String,
        json: String = "{}",
    ) = runBlockingWithTimeout {
        first { it.definition.name == name }.call(args(json))
    }

    private fun List<ChatTool>.fails(
        name: String,
        json: String,
    ) = assertThrows(ToolInputException::class.java) { call(name, json) }.message!!

    @Test
    fun `open_symbol clicks a name in the root file and reopening it shows the open card`() {
        val canvas = FakeCanvas()
        val first =
            canvas.model.open(
                CANVAS_ROOT,
                CardKind.SYMBOL,
                CardAnchor(0, 3, 0),
                "src/Main.kt",
                0,
                rootText,
                SymbolRef("src/Main.kt", "main", "FUNCTION"),
            )
        canvas.sources[first.id] = canvas.sources.getValue(CANVAS_ROOT)
        val tools = canvasTools(canvas, first.id)

        val opened = tools.call("open_symbol", """{"card":"root","name":"run"}""")
        val card = canvas.model.cards.last()
        assertEquals(CANVAS_ROOT, card.parentId)
        assertEquals(2, card.anchor.line)
        assertEquals(
            """
            Opened card ${card.id} on the canvas: function run() at src/App.kt:2, from the root file line 3.
            Source (lines 2-2):
            2:     fun run() { store.save() }
            """.trimIndent(),
            opened,
        )
        assertTrue(tools.call("open_symbol", """{"card":"root","name":"run","line":3}""").startsWith("Card ${card.id} was already open"))
        assertEquals(listOf(card.id, card.id), canvas.shown)

        assertTrue(tools.fails("open_symbol", """{"card":"root","name":"run","line":2}""").contains("list_symbols"))
        assertTrue(tools.fails("open_symbol", """{"card":"nope","name":"run"}""").contains("No card 'nope'"))
    }

    @Test
    fun `the root file's chat takes the root file as its current card`() {
        val canvas = FakeCanvas()
        val tools = canvasTools(canvas, CANVAS_ROOT)
        assertTrue(tools.call("read_card").startsWith("Root file src/Main.kt\n"))
        tools.call("open_symbol", """{"name":"run"}""")
        val card =
            canvas.model.cards
                .drop(1)
                .single()
        assertEquals(CANVAS_ROOT, card.parentId)
        tools.call("open_declaration", """{"path":"src/Store.kt","name":"save"}""")
        assertEquals(
            "Cards it opens attach to the root file",
            listOf(CANVAS_ROOT, CANVAS_ROOT),
            canvas.model.cards
                .drop(1)
                .map { it.parentId },
        )
        val overview = tools.call("canvas_overview")
        assertTrue(overview, overview.startsWith("Root file: src/Main.kt [root] (current card)\n"))
        assertFalse(overview, overview.contains("on the current chain"))
    }

    @Test
    fun `a name leading to several declarations asks for a target, and list_symbols numbers them`() {
        val canvas = FakeCanvas()
        val main = canvas.model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 3, 0), "src/Main.kt", 0, "fun")
        canvas.sources[main.id] = canvas.sources.getValue(CANVAS_ROOT)
        val tools = canvasTools(canvas, main.id)
        val error = tools.fails("open_symbol", """{"name":"log"}""")
        assertTrue(error, error.contains("1) log(String)") && error.contains("2) log(Int)"))
        tools.call("open_symbol", """{"name":"log","target":2}""")
        assertEquals(
            "src/Log.kt",
            canvas.model.cards
                .last()
                .filePath,
        )
        assertEquals(
            1,
            canvas.model.cards
                .last()
                .firstLine,
        )

        assertEquals(
            """
            Symbols in card ${main.id}, lines 1-5:
            2: App → App · class · src/App.kt:1
            3: run → run() · function in App · src/App.kt:2
            4: log → 1) log(String) · function · src/Log.kt:1; 2) log(Int) · function · src/Log.kt:2
            """.trimIndent(),
            tools.call("list_symbols"),
        )
        assertEquals(
            "Symbols in the root file, lines 3-3:\n3: run → run() · function in App · src/App.kt:2",
            tools.call("list_symbols", """{"card":"root","start_line":3,"end_line":3}"""),
        )
        assertTrue(tools.call("list_symbols", """{"name":"zzz"}""").startsWith("No clickable symbols matching 'zzz'"))
    }

    @Test
    fun `open_selection opens whole lines without their indentation`() {
        val canvas = FakeCanvas()
        val main = canvas.model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 3, 0), "src/Main.kt", 0, "fun")
        canvas.sources[main.id] = canvas.sources.getValue(CANVAS_ROOT)
        val tools = canvasTools(canvas, main.id)
        tools.call("open_selection", """{"start_line":2,"end_line":3}""")
        val selection = canvas.model.cards.last()
        assertEquals("val app = App()\n    app.run()", selection.text)
        assertEquals(1, selection.anchor.line)
        assertEquals(main.id, selection.parentId)
        assertTrue(tools.fails("open_selection", """{"start_line":9}""").contains("within 1-5"))
    }

    @Test
    fun `open_declaration and open_file reach outside the chain, attached to the current card`() {
        val canvas = FakeCanvas()
        runBlockingWithTimeout { canvas.openSymbol(CANVAS_ROOT, at(rootText, "run", 3).first, at(rootText, "run", 3).last + 1, 2) }
        val run =
            canvas.model.cards
                .drop(1)
                .single()
        val tools = canvasTools(canvas, run.id)

        val opened = tools.call("open_declaration", """{"path":"src/Store.kt","name":"save"}""")
        val save = canvas.model.cards.last()
        assertEquals(run.id, save.parentId)
        assertEquals("The arrow starts where the name is used", "    fun run() { store.".length, save.anchor.startOffset)
        assertTrue(opened, opened.startsWith("Opened card ${save.id} on the canvas: function save() at src/Store.kt:4"))
        assertTrue(tools.fails("open_declaration", """{"path":"src/Log.kt","name":"log"}""").contains("more than once"))
        tools.call("open_declaration", """{"path":"src/Log.kt","name":"log","line":2,"from_card":"root","from_line":4}""")
        val log = canvas.model.cards.last()
        assertEquals(CANVAS_ROOT, log.parentId)
        assertEquals(3, log.anchor.line)
        assertEquals(1, log.firstLine)
        assertTrue(tools.fails("open_declaration", """{"path":"src/Log.kt","name":"nothing"}""").contains("search_text"))

        tools.call("open_file", """{"path":"src/Log.kt"}""")
        val file = canvas.model.cards.last()
        assertTrue(file.wholeFile)
        assertEquals(run.id, file.parentId)
        assertTrue(tools.fails("open_file", """{"path":"../secret"}""").contains("No project file"))
    }

    @Test
    fun `opening tools share a per-reply allowance while reading tools do not count`() {
        val canvas = FakeCanvas()
        val main = canvas.model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 3, 0), "src/Main.kt", 0, "fun")
        canvas.sources[main.id] = canvas.sources.getValue(CANVAS_ROOT)
        val tools = canvasTools(canvas, main.id, maxOpened = 1)
        tools.call("open_symbol", """{"name":"run"}""")
        tools.call("canvas_overview")
        tools.call("show_card", """{"card":"current"}""")
        assertTrue(tools.fails("open_symbol", """{"name":"App"}""").contains("opened 1 cards"))
        canvasTools(canvas, main.id, maxOpened = 1).call("open_symbol", """{"name":"App"}""")
        assertEquals("A fresh reply gets a fresh allowance", 4, canvas.model.cards.size)
    }

    @Test
    fun `a card's chat starts with the walking tools and finds the others with search_tools`() {
        val canvas = FakeCanvas()
        val main = canvas.model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 3, 0), "src/Main.kt", 0, "fun")
        val registry = canvasToolRegistry(canvas, main.id)
        assertEquals(canvasTools(canvas, main.id).map { it.definition.name }, registry.tools.map { it.definition.name })
        val tools = ToolSet(registry.select(*CANVAS_CHAT_TOOLS.toTypedArray()), registry)
        assertEquals(setOf("read_card", "list_symbols", "open_symbol", SEARCH_TOOLS), tools.names)
        val found = runBlockingWithTimeout { tools[SEARCH_TOOLS]!!.call(args("""{"query":"open a card for a whole file"}""")) }
        assertTrue(found, found.contains("- open_file:"))
        assertEquals(setOf("read_card", "list_symbols", "open_symbol", SEARCH_TOOLS, "open_file"), tools.names)

        val shown = runBlockingWithTimeout { tools[SEARCH_TOOLS]!!.call(args("""{"query":"show_card"}""")) }
        assertTrue(shown, shown.startsWith("Loaded 1 tool;"))
        assertEquals(setOf("read_card", "list_symbols", "open_symbol", SEARCH_TOOLS, "open_file", "show_card"), tools.names)

        val usagesLoaded = runBlockingWithTimeout { tools[SEARCH_TOOLS]!!.call(args("""{"query":"find_usages"}""")) }
        assertTrue(usagesLoaded, usagesLoaded.startsWith("Loaded 1 tool;"))
        val saveCard = runBlockingWithTimeout { canvas.openSymbol(CANVAS_ROOT, 0, 3, 5) }
        val saveTools = canvasTools(canvas, saveCard.id)
        assertEquals(
            """
            Usages of save() (1 sites):
            - Call at src/App.kt:2 in run() · function in App · src/App.kt:2
            """.trimIndent(),
            saveTools.call("find_usages"),
        )
    }

    @Test
    fun `canvas_overview shows every chain and marks the current one, and read_card reads any card`() {
        val canvas = FakeCanvas()
        val run =
            runBlockingWithTimeout { canvas.openSymbol(CANVAS_ROOT, at(rootText, "run", 3).first, at(rootText, "run", 3).last + 1, 2) }
        canvas.model.setSummary(run.id, "Runs the app.")
        val other =
            runBlockingWithTimeout { canvas.openSymbol(CANVAS_ROOT, at(rootText, "App", 2).first, at(rootText, "App", 2).last + 1, 1) }
        val tools = canvasTools(canvas, run.id)
        assertEquals(
            """
            Root file: src/Main.kt [root]
            - run() [card ${run.id}]: function run() at src/App.kt:2, from line 3 (current card)
              Summary: Runs the app.
            - App [card ${other.id}]: function App at src/App.kt:1-3, from line 2
            """.trimIndent(),
            tools.call("canvas_overview"),
        )

        val read = tools.call("read_card", """{"card":"${other.id}","start_line":2,"end_line":2}""")
        assertEquals(
            """
            Card ${other.id}: function App at src/App.kt:1-3
            Opened from: the root file, line 2
            Source (lines 2-2):
            2:     fun run() { store.save() }
            [truncated; use read_file path src/App.kt from line 3]
            """.trimIndent(),
            read,
        )
        assertTrue(tools.call("read_card", """{"card":"root"}""").contains("4:     log(\"done\")"))
        assertTrue(tools.fails("show_card", """{"card":"root"}""").contains("always shown"))
        assertFalse(canvas.shown.contains("root"))
        assertEquals(listOf(CANVAS_ROOT, run.id, other.id), canvas.model.cards.map { it.id })
    }

    @Test
    fun `show_call_chain opens each symbol from the previous card and stops where the chain leaves the code`() {
        val canvas = FakeCanvas()
        val tools = canvasTools(canvas, CANVAS_ROOT)
        // Local models sometimes quote ids or keep the # of the context.
        val shown = tools.call("show_call_chain", """{"symbol_ids":["2","#5"]}""")
        val (_, run, save) = canvas.model.cards
        assertEquals(CANVAS_ROOT, run.parentId)
        assertEquals(run.id, save.parentId)
        assertEquals("save()", save.symbol?.name)
        assertTrue(
            shown,
            shown.startsWith("Shown on the canvas: run() [card ${run.id}] → save() [card ${save.id}].\nOpened card ${save.id}"),
        )
        assertEquals(save.id, canvas.shown.last())

        // Open cards are shown again without using the reply's allowance.
        val again = canvasTools(canvas, CANVAS_ROOT, maxOpened = 0).call("show_call_chain", """{"symbol_ids":[2,5]}""")
        assertTrue(again, again.contains("Card ${save.id} was already open"))
        assertEquals(3, canvas.model.cards.size)

        val stopped = tools.call("show_call_chain", """{"symbol_ids":[2,3]}""")
        assertTrue(stopped, stopped.contains("Stopped at step 2: #3 log(String) is not linked from #2's card. It links to: #5 save()."))
        assertTrue(
            tools
                .fails(
                    "show_call_chain",
                    """{"symbol_ids":[5]}""",
                ).contains("Nothing was shown: #5 save() is not linked from the root file"),
        )
        for (bad in listOf(
            """{"symbol_ids":[]}""",
            """{"symbol_ids":["x"]}""",
            """{"symbol_ids":[-1]}""",
        )) {
            tools.fails("show_call_chain", bad)
        }
        assertEquals(3, canvas.model.cards.size)

        val fresh = FakeCanvas()
        val limited = canvasTools(fresh, CANVAS_ROOT, maxOpened = 1).call("show_call_chain", """{"symbol_ids":[2,5]}""")
        assertTrue(limited, limited.contains("Stopped at step 2: this reply has opened 1 cards"))
        assertEquals(2, fresh.model.cards.size)
    }

    @Test
    fun `graph tools come with an explored graph and call paths start from the card's links`() {
        val canvas = FakeCanvas()
        assertTrue(canvasTools(canvas, CANVAS_ROOT).none { it.definition.name in setOf("find_symbols", "inspect_symbol", "call_path") })
        val asked = mutableListOf<String>()
        canvas.graph =
            object : CanvasGraph {
                override fun findSymbols(
                    query: String,
                    kind: dev.insight.graph.SymbolKind?,
                    limit: Int,
                ) = "find $query $kind $limit".also {
                    asked +=
                        it
                }

                override suspend fun inspect(id: Int) = "inspect $id".also { asked += it }

                override fun callPaths(
                    from: Int?,
                    roots: List<Int>,
                    target: Int,
                    maxDepth: Int,
                ) = "paths $from $roots $target $maxDepth".also { asked += it }

                override suspend fun callers(id: Int) = CallerLookup(emptyList())
            }
        val tools = canvasTools(canvas, CANVAS_ROOT)
        assertEquals("find save FUNCTION 30", tools.call("find_symbols", """{"query":"save","kind":"function"}"""))
        assertEquals("inspect 5", tools.call("inspect_symbol", """{"id":"#5"}"""))
        assertEquals("paths null [1, 2, 3, 4] 5 8", tools.call("call_path", """{"to":5}"""))
        assertEquals("paths 2 [] 5 15", tools.call("call_path", """{"to":5,"from":2,"max_depth":40}"""))
        assertTrue(tools.fails("find_symbols", """{"query":"x","kind":"module"}""").contains("kind must be"))
        assertTrue(tools.fails("inspect_symbol", """{"id":"save"}""").contains("symbol id"))
        assertEquals(4, asked.size)
        assertTrue("Reading the graph changes nothing on the canvas", canvas.model.cards.size == 1)
    }

    @Test
    fun `read_card lists the gap summaries that still match the source`() {
        val canvas = FakeCanvas()
        canvas.model.addGapSummary(CANVAS_ROOT, GapSummary(1, 1, canvas.sources.getValue(CANVAS_ROOT).gapHash(1, 1)!!, "Creates the app."))
        canvas.model.addGapSummary(CANVAS_ROOT, GapSummary(3, 3, 42, "Stale."))
        val read = canvasTools(canvas, CANVAS_ROOT).call("read_card", """{"card":"root"}""")
        assertTrue(read, read.contains("Gap summaries (model-written):\n- lines 2-2: Creates the app.\nSource"))
        assertFalse(read.contains("Stale."))
    }

    @Test
    fun `read_card loads deferred source before reading metadata and formatting lines`() {
        val initialCard =
            CanvasCard(
                "c1",
                CANVAS_ROOT,
                CardKind.SYMBOL,
                CardAnchor(0, 3, 1),
                SymbolRef("src/App.kt", "run", "FUNCTION"),
                "src/App.kt",
                0,
                "old snapshot",
            )
        val model =
            CanvasSessionModel(
                CanvasSession(
                    "s1",
                    "src/Main.kt",
                    "Main",
                    0,
                    0,
                    listOf(canvasRootCard("src/Main.kt"), initialCard),
                ),
            )
        val sources = mutableMapOf<String, CanvasSource>()
        var loadedCount = 0
        val actions =
            object : CanvasActions {
                override val session: CanvasSession get() = model.session

                override fun source(cardId: String): CanvasSource? = sources[cardId]

                override suspend fun loadSource(cardId: String): CanvasSource? {
                    loadedCount++
                    if (cardId == "c1" && cardId !in sources) {
                        val freshText = "fun run() {\n    line11()\n    line12()\n}"
                        model.restoreSnapshot("c1", CardAnchor(10, 13, 5), 10, freshText)
                        sources["c1"] = CanvasSource(freshText, emptyList(), 10, "src/App.kt", null, 2)
                    }
                    return sources[cardId]
                }

                override fun target(id: Int): CanvasTarget? = null

                override suspend fun declarations(
                    path: String,
                    name: String,
                ): List<CanvasTarget> = emptyList()

                override suspend fun openSymbol(
                    parentId: String,
                    start: Int,
                    end: Int,
                    target: Int,
                ) = error("unused")

                override suspend fun openSelection(
                    parentId: String,
                    start: Int,
                    end: Int,
                ) = error("unused")

                override suspend fun openFile(
                    parentId: String,
                    start: Int,
                    end: Int,
                    path: String,
                ) = error("unused")

                override suspend fun show(cardId: String) = Unit
            }
        val read = canvasTools(actions, CANVAS_ROOT).call("read_card", """{"card":"c1","start_line":12,"end_line":13}""")
        assertEquals(1, loadedCount)
        assertEquals(
            """
            Card c1: function run at src/App.kt:11-14
            Opened from: the root file, line 6
            Source (lines 12-13):
            12:     line11()
            13:     line12()
            [truncated; use read_file path src/App.kt from line 14]
            """.trimIndent(),
            read,
        )
    }

    private val readFile =
        dev.insight.agent.objectTool("read_file", "Read a file.", com.google.gson.JsonObject()) { "file" }

    private fun assistant(
        canvas: FakeCanvas,
        focused: () -> String?,
        subagent: dev.insight.llm.CompletionFn? = null,
    ) = canvasAssistantTools(canvas, { CanvasViewState(focused()) }, listOf(readFile), subagent)

    @Test
    fun `the assistant starts with its own tools, and loads project reads and the other canvas tools by topic`() {
        val canvas = FakeCanvas()
        canvas.graph = FakeGraph()
        val tools = assistant(canvas, { null }, subagent = { dev.insight.llm.Completion("done") })
        assertEquals(
            listOf("focus_card", "open_file", "trace_callers", "ask_card_chat", "delegate_task"),
            tools.initial.map { it.definition.name },
        )
        val registered = tools.registry.tools.map { it.definition.name }
        assertFalse("focus_card replaces show_card", "show_card" in registered)
        assertTrue(
            registered.containsAll(
                listOf("canvas_overview", "read_card", "open_symbol", "show_call_chain", "call_path", "find_symbols", "read_file"),
            ),
        )
        val set = ToolSet(tools.initial, tools.registry)
        assertTrue(SEARCH_TOOLS in set.names)
        assertTrue(set.loadable("open_symbol"))
        assertTrue(set.loadable("read_card"))
        assertTrue(set.loadable("read_file"))
        assertFalse(set.loadable("focus_card"))

        val withoutGraph = assistant(FakeCanvas(), { null }).initial.map { it.definition.name }
        assertFalse("trace_callers" in withoutGraph || "delegate_task" in withoutGraph)
    }

    @Test
    fun `current means the focused card at each call, else the root card`() {
        val canvas = FakeCanvas()
        canvas.model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 3, 0), "src/Main.kt", 0, "fun main() {")
        var focused: String? = null
        val tools = assistant(canvas, { focused }).registry.tools
        assertTrue(tools.call("read_card").startsWith("Root file src/Main.kt"))
        focused = "c1"
        assertTrue(tools.call("read_card").startsWith("Card c1: selection"))
        focused = "closed"
        assertTrue("A focused card that was closed falls back to the root", tools.call("read_card").startsWith("Root file"))
        val description =
            tools
                .first { it.definition.name == "read_card" }
                .definition.parameters
                .toString()
        assertTrue(description, description.contains("for the focused card"))
        assertTrue(canvasTools(canvas, "c1").call("read_card").startsWith("Card c1"))
    }

    @Test
    fun `focus_card points at a card or a line in it, the root included`() {
        val canvas = FakeCanvas()
        val tools = assistant(canvas, { null }).initial
        assertEquals("Focused card root: file Main.kt at src/Main.kt, line 3.", tools.call("focus_card", """{"card":"root","line":3}"""))
        assertEquals(listOf(CANVAS_ROOT to 3), canvas.focused)
        assertTrue(tools.fails("focus_card", """{"card":"nope"}""").contains("No card 'nope'"))
        assertTrue(tools.fails("focus_card", """{"card":"root","line":0}""").contains("line must be"))
    }

    @Test
    fun `ask_card_chat sends the request to that card's chat and returns its reply, a few times per reply`() {
        val canvas = FakeCanvas()
        canvas.model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 3, 0), "src/Main.kt", 0, "fun main() {")
        val tools = assistant(canvas, { "c1" }).initial
        assertEquals(
            "Reply of card c1's chat (shown there):\nAnswer of c1: Why?",
            tools.call("ask_card_chat", """{"card":"current","request":" Why? "}"""),
        )
        tools.call("ask_card_chat", """{"card":"root","request":"And?"}""")
        tools.call("ask_card_chat", """{"card":"root","request":"More?"}""")
        assertTrue(tools.fails("ask_card_chat", """{"card":"c1","request":"Again"}""").contains("asked card chats 3 times"))
        assertEquals(listOf("c1" to "Why?", CANVAS_ROOT to "And?", CANVAS_ROOT to "More?"), canvas.asked)
    }

    @Test
    fun `trace_callers reports an inconclusive search when all sites were filtered out`() {
        val canvas = FakeCanvas()
        canvas.graph = FakeGraph(mapOf(5 to CallerLookup(emptyList(), truncated = true)))
        val traced = assistant(canvas, { null }).initial.call("trace_callers", """{"id":5}""")
        assertTrue(traced, traced.contains("search truncated"))
        assertFalse(traced, traced.contains("entry point"))
        assertFalse(traced, traced.contains("No callers found in the project"))
    }

    @Test
    fun `trace_callers lists callers up to entry points and opens chains entry point first`() {
        val canvas = FakeCanvas()
        val graph =
            FakeGraph(
                mapOf(
                    5 to CallerLookup(listOf(CallerSite(2, "src/App.kt", 2), CallerSite(3, "src/Log.kt", 1, call = false))),
                    3 to CallerLookup(emptyList(), terminal = "declared outside the project"),
                ),
            )
        canvas.graph = graph
        val tools = assistant(canvas, { null }).initial
        val traced = tools.call("trace_callers", """{"id":5}""")
        assertTrue(traced, traced.contains("#5 save() · function in Store · src/Store.kt:4"))
        assertTrue(traced, traced.contains("  ← #2 run() · function in App · src/App.kt:2 — call at src/App.kt:2 [entry point"))
        val reference = "← #3 log(String) · function · src/Log.kt:1 — reference at src/Log.kt:1 [not followed: declared"
        assertTrue(traced, traced.contains(reference))
        assertTrue(traced, traced.contains("Chains, outermost first:\n1. #2 run() → #5 save()\n2. #3 log(String) → #5 save()"))
        assertEquals("Tracing changes nothing", 1, canvas.model.cards.size)

        val opened = tools.call("trace_callers", """{"id":5,"open_chains":1,"from_card":"root"}""")
        assertTrue(opened, opened.contains("Chain 1 opened: run() [card c1] → save() [card c2]"))
        assertEquals(listOf(CANVAS_ROOT, "c1", "c2"), canvas.model.cards.map { it.id })
        assertEquals("c1", canvas.model.card("c2")!!.parentId)
        assertEquals("The entry point is shown", "c1", canvas.shown.last())

        assertTrue(tools.fails("trace_callers", "{}").contains("does not show a single symbol"))
        assertTrue(tools.call("trace_callers", """{"card":"c2"}""").startsWith("Callers of #5 save()"))
    }

    @Test
    fun `open_file succeeds from a parent card with empty source unless from_line is passed`() {
        val canvas = FakeCanvas()
        canvas.sources[CANVAS_ROOT] = CanvasSource("", emptyList(), 0, "notes.txt", null)
        val tools = canvasTools(canvas, CANVAS_ROOT)

        val opened = tools.call("open_file", """{"path":"src/Log.kt"}""")
        assertTrue(opened, opened.contains("Opened card c1 on the canvas"))
        assertEquals("src/Log.kt", canvas.model.card("c1")?.filePath)

        val failed = tools.fails("open_file", """{"path":"src/Log.kt","from_line":1}""")
        assertTrue(failed, failed.contains("has no source lines to anchor from_line"))
    }
}
