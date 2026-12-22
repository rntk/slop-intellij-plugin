package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatTool
import dev.insight.llm.Completion
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.review.DEFAULT_GAP_MAX_LINES
import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.ReviewTopics
import dev.insight.review.SourceOutline
import dev.insight.review.reviewFingerprint
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsTest {
    private val sampleText = (1..80).joinToString("\n") { "line $it" }

    @Test
    fun `units of a code file read their text from it instead of keeping a copy`() {
        var disk: String? = "import a.B\n\nfun one() {\n}\n\nfun two() = 2\n"
        val text = disk!!
        val file =
            CodeFile.deferred(
                path = "A.kt",
                absolutePath = "/p/A.kt",
                fingerprint = reviewFingerprint("code", "A.kt", text),
                chunks = emptyList(),
                stamp = 1L,
                length = text.length.toLong(),
                fileTypeName = "Kotlin",
                lineCount = 6,
                textLength = text.length,
                utf8Size = text.length,
                store = null,
            ) { disk }
        val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "one", 3..4), decl(RadarSymbolKind.FUNCTION, "two", 6..6)))
        val extraction = deepTopicExtraction(file, outline, null, null, listOf(DeepTopicImport("a.B", 1..1)))
        val (one, two) = extraction.units.filter { it.symbolKind == RadarSymbolKind.FUNCTION }
        val held = extractDeepTopicUnitsFromOutline("A.kt", "/p/A.kt", text, outline).filter { it.symbolKind == RadarSymbolKind.FUNCTION }

        assertEquals(listOf("fun one() {\n}", "fun two() = 2"), listOf(one.text, two.text))
        assertEquals(held.map { it.fingerprint to it.indexHash }, listOf(one, two).map { it.fingerprint to it.indexHash })
        assertEquals("import a.B", extraction.imports.single().text)
        assertEquals(text, one.fileText)
        assertTrue(one.textNeedsMaterialization)

        disk = null
        file.dropText()
        val shown = deepTopicDocument(extraction.units, emptyMap(), 1).files.single()
        assertTrue(shown.text, shown.text.startsWith("A.kt changed or became unavailable"))
    }

    private fun decl(
        kind: RadarSymbolKind,
        name: String,
        lines: IntRange,
        children: List<OutlineDeclaration> = emptyList(),
        symbols: RadarSymbols = RadarSymbols(mapOf(kind to 1)),
    ) = OutlineDeclaration(kind, name, lines, bytes = 100, symbols = symbols, children = children)

    @Test
    fun `container classes decompose into member functions while properties and variables are skipped and leaf types stay single units`() {
        val outline =
            SourceOutline(
                listOf(
                    decl(
                        RadarSymbolKind.CLASS,
                        "UserService",
                        10..50,
                        children =
                            listOf(
                                decl(RadarSymbolKind.PROPERTY, "repo", 11..11),
                                decl(RadarSymbolKind.CONSTANT, "MAX_USERS", 12..12),
                                decl(RadarSymbolKind.VARIABLE, "cache", 13..13),
                                decl(RadarSymbolKind.FUNCTION, "findUser", 15..25),
                                decl(
                                    RadarSymbolKind.CLASS,
                                    "Helper",
                                    30..45,
                                    children = listOf(decl(RadarSymbolKind.FUNCTION, "normalize", 32..40)),
                                ),
                            ),
                    ),
                    decl(
                        RadarSymbolKind.CLASS,
                        "PropsOnlyConfig",
                        51..54,
                        children = listOf(decl(RadarSymbolKind.PROPERTY, "timeout", 52..52)),
                    ),
                    decl(RadarSymbolKind.STRUCT, "UserDto", 55..60),
                    decl(RadarSymbolKind.FUNCTION, "topHelper", 65..75),
                    decl(RadarSymbolKind.VARIABLE, "topVar", 76..76),
                ),
            )

        val units = extractDeepTopicUnitsFromOutline("src/UserService.kt", "/p/src/UserService.kt", sampleText, outline)
        val declarations = units.filterNot { it.isGap }
        assertEquals(
            listOf(
                "src/UserService.kt#UserService.findUser:15",
                "src/UserService.kt#UserService.Helper.normalize:32",
                "src/UserService.kt#PropsOnlyConfig:51",
                "src/UserService.kt#UserDto:55",
                "src/UserService.kt#topHelper:65",
            ),
            declarations.map { it.path },
        )
        assertEquals(listOf("function", "lines 15-25"), declarations[0].facts)
        assertEquals((15..25).joinToString("\n") { "line $it" }, declarations[0].text)
        assertEquals(15, declarations[0].firstLine)
        assertEquals("src/UserService.kt", declarations[0].filePath)
        assertTrue("uncovered lines outside declarations become gap units", units.any { it.isGap })
    }

    @Test
    fun `target symbol filtering extracts only members of picked class or leaf symbol`() {
        val outline =
            SourceOutline(
                listOf(
                    decl(
                        RadarSymbolKind.CLASS,
                        "UserService",
                        10..50,
                        children =
                            listOf(
                                decl(RadarSymbolKind.FUNCTION, "findUser", 15..25),
                                decl(RadarSymbolKind.FUNCTION, "saveUser", 28..45),
                            ),
                    ),
                    decl(RadarSymbolKind.FUNCTION, "unrelated", 55..70),
                ),
            )

        val classUnits =
            extractDeepTopicUnitsFromOutline(
                "src/UserService.kt",
                "/p/src/UserService.kt",
                sampleText,
                outline,
                targetLines = 10..50,
                targetName = "UserService",
            )
        assertEquals(
            listOf("UserService.findUser", "UserService.saveUser"),
            classUnits.filterNot { it.isGap }.map { it.qualifiedName },
        )

        val leafUnits =
            extractDeepTopicUnitsFromOutline(
                "src/UserService.kt",
                "/p/src/UserService.kt",
                sampleText,
                outline,
                targetLines = 55..70,
                targetName = "unrelated",
            )
        assertEquals(listOf("unrelated"), leafUnits.map { it.qualifiedName })

        val fallbackUnits =
            extractDeepTopicUnitsFromOutline(
                "src/UserService.kt",
                "/p/src/UserService.kt",
                sampleText,
                outline,
                targetLines = 72..76,
                targetName = "CustomBlock",
            )
        assertEquals(1, fallbackUnits.size)
        assertEquals("CustomBlock", fallbackUnits.single().qualifiedName)
        assertEquals(72..76, fallbackUnits.single().lines)
    }

    @Test
    fun `empty outline falls back to single file unit and disambiguates duplicates`() {
        val fileFallback =
            extractDeepTopicUnitsFromOutline(
                "README.md",
                "/p/README.md",
                "hello\nworld",
                outline = SourceOutline.EMPTY,
            )
        assertEquals(listOf("README.md"), fileFallback.map { it.path })
        assertNull(fileFallback.single().symbolKind)

        val duplicateOutline =
            SourceOutline(
                listOf(
                    decl(RadarSymbolKind.FUNCTION, "init", 10..12),
                    decl(RadarSymbolKind.FUNCTION, "init", 10..12),
                ),
            )
        val duplicates =
            extractDeepTopicUnitsFromOutline("src/A.kt", "/p/src/A.kt", sampleText, duplicateOutline)
                .filterNot { it.isGap }
        assertEquals(listOf("src/A.kt#init:10", "src/A.kt#init:10 #2"), duplicates.map { it.path })
    }

    @Test
    fun `uncovered non-trivial code becomes unknown gap units while bare headers, trivial lines, and imports are skipped`() {
        val text =
            listOf(
                "package dev.example",
                "import a.B",
                "import c.(",
                "    D,",
                ")",
                "val topConst = 42",
                "fun topHelper() {}",
                "class Service {",
                "    private val state = mutableListOf<String>()",
                "    fun run() {",
                "        state.add(\"ok\")",
                "    }",
                "}",
                "val trailing = true",
            ).joinToString("\n")
        val outline =
            SourceOutline(
                listOf(
                    decl(RadarSymbolKind.FUNCTION, "topHelper", 7..7),
                    decl(
                        RadarSymbolKind.CLASS,
                        "Service",
                        8..13,
                        children = listOf(decl(RadarSymbolKind.FUNCTION, "run", 10..12)),
                    ),
                ),
            )
        val units =
            extractDeepTopicUnitsFromOutline(
                "src/Service.kt",
                "/p/src/Service.kt",
                text,
                outline,
                importRanges = listOf(2..2, 3..5),
            )
        assertEquals(
            listOf(
                "src/Service.kt#gap:6",
                "src/Service.kt#topHelper:7",
                "src/Service.kt#gap:8",
                "src/Service.kt#Service.run:10",
                "src/Service.kt#gap:14",
            ),
            units.map { it.path },
        )
        val gap = units[0]
        assertTrue(gap.isGap)
        assertNull(gap.symbolKind)
        assertEquals(UNKNOWN_GAP_KIND, gap.indexKind)
        assertEquals(UNKNOWN_GAP_UNIT, gap.kindLabel)
        assertEquals("Service.kt (unknown gap)", gap.qualifiedName)
        assertEquals(6..6, gap.lines)
        assertEquals("val topConst = 42", gap.text)
        assertEquals(listOf("unknown gap", "line 6"), gap.facts)
        assertEquals(listOf("unknown gap", "lines 8-9"), units[2].facts)
        assertFalse(units[3].isGap)

        val evidence = deepTopicEvidence(gap, offerTools = false)
        assertEquals(UNKNOWN_GAP_UNIT, evidence.fields["kind"])
        assertEquals("Service.kt (unknown gap)", evidence.fields["symbol"])
        assertEquals("6-6", evidence.fields["lines"])

        // When a container has only its header and closing brace outside its members, no gap is emitted.
        val cleanText =
            listOf(
                "package dev.example",
                "",
                "class Clean {",
                "    fun run() {}",
                "}",
            ).joinToString("\n")
        val cleanOutline =
            SourceOutline(
                listOf(
                    decl(
                        RadarSymbolKind.CLASS,
                        "Clean",
                        3..5,
                        children = listOf(decl(RadarSymbolKind.FUNCTION, "run", 4..4)),
                    ),
                ),
            )
        val cleanUnits = extractDeepTopicUnitsFromOutline("src/Clean.kt", "/p/src/Clean.kt", cleanText, cleanOutline)
        assertEquals(listOf("src/Clean.kt#Clean.run:4"), cleanUnits.map { it.path })

        // Targeted container extraction also fills gaps inside the targeted container.
        val targeted =
            extractDeepTopicUnitsFromOutline(
                "src/Service.kt",
                "/p/src/Service.kt",
                text,
                outline,
                targetLines = 8..13,
                targetName = "Service",
            )
        assertEquals(listOf(8..9, 10..12), targeted.map { it.lines })
        assertTrue(targeted[0].isGap)
        assertEquals("Service (unknown gap)", targeted[0].qualifiedName)
        assertEquals(units[2].fingerprint, targeted[0].fingerprint)
    }

    @Test
    fun `Python comments between functions do not create gap units`() {
        val text = "def first(): pass\n  # explanation\ndef second(): pass"
        val outline =
            SourceOutline(
                listOf(decl(RadarSymbolKind.FUNCTION, "first", 1..1), decl(RadarSymbolKind.FUNCTION, "second", 3..3)),
            )
        val units = extractDeepTopicUnitsFromOutline("app.py", "/p/app.py", text, outline)
        assertEquals(listOf("first", "second"), units.map { it.qualifiedName })
    }

    @Test
    fun `large unparsed gaps split into consecutive chunks`() {
        val total = DEFAULT_GAP_MAX_LINES + 5
        val text = (listOf("fun anchor() {}") + (2..total).map { "val extra$it = $it" }).joinToString("\n")
        val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "anchor", 1..1)))
        val units = extractDeepTopicUnitsFromOutline("src/Large.kt", "/p/src/Large.kt", text, outline)
        assertEquals(listOf(1..1, 2..(DEFAULT_GAP_MAX_LINES + 1), (DEFAULT_GAP_MAX_LINES + 2)..total), units.map { it.lines })
        assertEquals(listOf(false, true, true), units.map { it.isGap })
    }

    @Test
    fun `evidence formats numbered code with file head and marks truncation`() {
        val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "process", 40..45)))
        val unit = extractDeepTopicUnitsFromOutline("src/A.kt", "/p/src/A.kt", sampleText, outline).single { !it.isGap }

        val evidence = deepTopicEvidence(unit, offerTools = true)
        assertTrue(evidence.cut)
        assertEquals("src/A.kt", evidence.fields["path"])
        assertEquals("process", evidence.fields["symbol"])
        assertEquals("function", evidence.fields["kind"])
        assertEquals("40-45", evidence.fields["lines"])
        assertEquals(80, evidence.fields["file_lines"])
        val code = evidence.fields["code"] as String
        assertTrue(code.startsWith("40 | line 40"))
        assertTrue(code.endsWith("45 | line 45"))
        val head = evidence.fields["file_head"] as String
        assertEquals(DEEP_TOPIC_HEAD_LINES, head.lines().size)
        assertTrue(head.lines().first().endsWith("1 | line 1"))

        val hugeText = (1..400).joinToString("\n") { "val x$it = \"${"a".repeat(40)}\"" }
        val hugeUnit =
            extractDeepTopicUnitsFromOutline(
                "src/Huge.kt",
                "/p/src/Huge.kt",
                hugeText,
                SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "huge", 1..400))),
            ).single()
        val cutEvidence = deepTopicEvidence(hugeUnit, offerTools = false)
        assertTrue(cutEvidence.cut)
        assertTrue((cutEvidence.fields["code_cut_at_line"] as Int) > 1)
    }

    @Test
    fun `file head is bounded when a line before the symbol is long`() {
        val text = "val data = \"${"x".repeat(50_000)}\"\n" + (2..40).joinToString("\n") { "line $it" }
        val unit =
            extractDeepTopicUnitsFromOutline(
                "src/D.kt",
                "/p/src/D.kt",
                text,
                SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "f", 35..36))),
            ).single { !it.isGap }
        val evidence = deepTopicEvidence(unit, offerTools = false)
        val head = evidence.fields["file_head"] as String
        assertTrue(head.length <= DEEP_TOPIC_HEAD_MAX_CHARS)
        assertTrue(head.lines().first().endsWith("…"))
        assertEquals(true, evidence.fields["file_head_cut"])
        assertEquals(DEEP_TOPIC_HEAD_LINES, head.lines().size)
    }

    @Test
    fun `generator classifies symbols and gap units with tools and retains unchanged labels`() =
        runBlockingWithTimeout {
            val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "loadConfig", 10..15)))
            val paddedText = (1..80).joinToString("\n") { if (it in 10..15) "line $it" else "" }
            val units = extractDeepTopicUnitsFromOutline("src/Cfg.kt", "/p/src/Cfg.kt", paddedText, outline)
            var topics = ReviewTopics(units)
            val reasons = HashMap<String, String>()
            val reads = mutableListOf<String>()
            val reader =
                object : ChatTool {
                    override val definition = LlmTool("read_file", "Read", JsonParser.parseString("""{"type":"object"}""").asJsonObject)

                    override suspend fun call(arguments: JsonObject): String {
                        reads += arguments["path"].asString
                        return "object Defaults"
                    }
                }
            var calls = 0
            val advertised = mutableListOf<List<String>>()
            val run =
                deepTopicGenerator({ request ->
                    calls++
                    advertised += request.tools.map { it.name }

                    fun call(
                        name: String,
                        args: String,
                    ) = Completion("", toolCalls = listOf(LlmToolCall("call-$calls", name, JsonParser.parseString(args).asJsonObject)))
                    when {
                        "read_file" !in request.tools.map { it.name } -> call("search_tools", """{"query":"read_file"}""")
                        reads.isEmpty() -> call("read_file", """{"path":"src/Defaults.kt"}""")
                        else ->
                            Completion(
                                """{"topic":"Configuration > Loading > Defaults","reason":"Loads default configuration values."}""",
                            )
                    }
                }, listOf(reader)).run(
                    topics,
                    focus = "",
                    save = { path, topic -> topics.assign(path, topic).also { topics = it } },
                    onAnswer = { path, answer -> deepTopicReason(answer)?.let { reasons[path] = it } },
                )

            assertEquals(3, calls)
            assertEquals("project tools load on demand", listOf("search_tools"), advertised.first())
            assertEquals(listOf("src/Defaults.kt"), reads)
            assertEquals("Configuration > Loading > Defaults", run.topics.labels[units.single().path])
            assertEquals("Loads default configuration values.", reasons[units.single().path])

            val summaryTree = deepTopicReasons(units, reasons)
            val fileNode = summaryTree.tree.nodes.first { it.path == units.single().path }
            assertEquals("Loads default configuration values.", summaryTree.text(fileNode.id))

            val retained =
                deepTopicsFor(
                    extractDeepTopicUnitsFromOutline("src/Cfg.kt", "/p/src/Cfg.kt", paddedText, outline),
                    run.topics,
                )
            assertEquals(run.topics.labels, retained.labels)
        }

    @Test
    fun `generator classifies unknown gap units end to end`() =
        runBlockingWithTimeout {
            val text = "val fallbackConfig = mapOf(\"a\" to 1)\nfun loadConfig() {}"
            val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "loadConfig", 2..2)))
            val units = extractDeepTopicUnitsFromOutline("src/Cfg.kt", "/p/src/Cfg.kt", text, outline)
            val gap = units.single { it.isGap }
            var topics = ReviewTopics(units)
            val kindsSeen = mutableListOf<String>()
            val run =
                deepTopicGenerator({ request ->
                    val user = request.messages.last().content
                    if ("unknown gap" in user) kindsSeen += UNKNOWN_GAP_UNIT
                    Completion("""{"topic":"Configuration > Defaults","reason":"Defines fallback config."}""")
                }, emptyList()).run(
                    topics,
                    focus = "",
                    save = { path, topic -> topics.assign(path, topic).also { topics = it } },
                )
            assertEquals(listOf(UNKNOWN_GAP_UNIT), kindsSeen)
            assertEquals("Configuration > Defaults", run.topics.labels[gap.path])
        }
}
