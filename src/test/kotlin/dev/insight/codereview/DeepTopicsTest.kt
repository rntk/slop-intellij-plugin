package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatTool
import dev.insight.llm.Completion
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.ReviewTopics
import dev.insight.review.SourceOutline
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsTest {
    private val sampleText = (1..80).joinToString("\n") { "line $it" }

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
        assertEquals(
            listOf(
                "src/UserService.kt#UserService.findUser:15",
                "src/UserService.kt#UserService.Helper.normalize:32",
                "src/UserService.kt#PropsOnlyConfig:51",
                "src/UserService.kt#UserDto:55",
                "src/UserService.kt#topHelper:65",
            ),
            units.map { it.path },
        )
        assertEquals(listOf("function", "lines 15-25"), units[0].facts)
        assertEquals((15..25).joinToString("\n") { "line $it" }, units[0].text)
        assertEquals(15, units[0].firstLine)
        assertEquals("src/UserService.kt", units[0].filePath)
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
            classUnits.map { it.qualifiedName },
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
        val duplicates = extractDeepTopicUnitsFromOutline("src/A.kt", "/p/src/A.kt", sampleText, duplicateOutline)
        assertEquals(listOf("src/A.kt#init:10", "src/A.kt#init:10 #2"), duplicates.map { it.path })
    }

    @Test
    fun `evidence formats numbered code with file head and marks truncation`() {
        val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "process", 40..45)))
        val unit = extractDeepTopicUnitsFromOutline("src/A.kt", "/p/src/A.kt", sampleText, outline).single()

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
            ).single()
        val evidence = deepTopicEvidence(unit, offerTools = false)
        val head = evidence.fields["file_head"] as String
        assertTrue(head.length <= DEEP_TOPIC_HEAD_MAX_CHARS)
        assertTrue(head.lines().first().endsWith("…"))
        assertEquals(true, evidence.fields["file_head_cut"])
        assertEquals(DEEP_TOPIC_HEAD_LINES, head.lines().size)
    }

    @Test
    fun `generator classifies symbols with tools and retains unchanged labels`() =
        runBlockingWithTimeout {
            val outline = SourceOutline(listOf(decl(RadarSymbolKind.FUNCTION, "loadConfig", 10..15)))
            val units = extractDeepTopicUnitsFromOutline("src/Cfg.kt", "/p/src/Cfg.kt", sampleText, outline)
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
                    extractDeepTopicUnitsFromOutline("src/Cfg.kt", "/p/src/Cfg.kt", sampleText, outline),
                    run.topics,
                )
            assertEquals(run.topics.labels, retained.labels)
        }
}
