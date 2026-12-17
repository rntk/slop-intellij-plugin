package dev.insight.review.constructs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatTool
import dev.insight.codereview.CodeFile
import dev.insight.llm.Completion
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.review.ReviewTopics
import dev.insight.review.topicOutline
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructTopicsTest {
    private val text = (1..80).joinToString("\n") { "line $it" }
    private val source = CodeFile("src/a/Main.kt", "/p/src/a/Main.kt", text)
    private val first = ConstructRange(40, 44, ConstructKind.TRY_CATCH, "catch (IOException)", "try/catch")
    private val second = ConstructRange(60, 60, ConstructKind.THROW_RAISE, "throw IllegalStateException", "throw")
    private val file = FileConstructs("src/a/Main.kt", "/p/src/a/Main.kt", listOf(first, second))
    private val report = ConstructReport(listOf(file), 1, 0)

    @Test fun `every site becomes a source named by its file and lines`() {
        val sites = constructSiteSources(report, mapOf(source.path to source))
        assertEquals(listOf("src/a/Main.kt:40-44", "src/a/Main.kt:60-60"), sites.map { it.path })
        assertEquals(listOf("Try / Catch", "catch (IOException)"), sites[0].facts)
        // The shown text is the site with a few lines around it.
        assertEquals((37..47).joinToString("\n") { "line $it" }, sites[0].text)
        assertEquals("/p/src/a/Main.kt", sites[0].absolutePath)
    }

    @Test fun `duplicate spans and removed sites get distinct names`() {
        val removed = first.copy(side = ConstructSide.BEFORE)
        val twice = FileConstructs(file.path, file.absolutePath, listOf(first, first.copy(kind = ConstructKind.ASSERTION), removed))
        val sites = constructSiteSources(ConstructReport(listOf(twice), 1, 0), mapOf(source.path to source))
        assertEquals(listOf("src/a/Main.kt:40-44", "src/a/Main.kt:40-44 #2", "src/a/Main.kt:40-44 (removed)"), sites.map { it.path })
    }

    @Test fun `evidence marks the site in numbered context with the file head and is always cut`() {
        val site = constructSiteSources(report, mapOf(source.path to source)).first()
        val evidence = constructTopicEvidence(site)
        assertTrue(evidence.cut)
        assertEquals("src/a/Main.kt", evidence.fields["path"])
        assertEquals("Try / Catch: catch (IOException)", evidence.fields["construct"])
        assertEquals(80, evidence.fields["file_lines"])
        val code = evidence.fields["code"] as String
        assertTrue(code.lines().first().contains("20 | line 20"))
        assertTrue(code.lines().any { it.startsWith(">") && it.contains("42 | line 42") })
        assertTrue(code.lines().last().contains("64 | line 64"))
        val head = evidence.fields["file_head"] as String
        assertEquals(19, head.lines().size)
        assertTrue(head.lines().first().endsWith("1 | line 1"))
    }

    @Test fun `topics survive while the site text is unchanged`() {
        val sites = constructSiteSources(report, mapOf(source.path to source))
        val labeled = ReviewTopics(sites).assign(sites[0].path, "Log and continue > I/O")
        assertEquals(labeled.labels, constructTopicsFor(constructSiteSources(report, mapOf(source.path to source)), labeled).labels)
        val edited = CodeFile(source.path, source.absolutePath, text + "\nmore")
        assertTrue(constructTopicsFor(constructSiteSources(report, mapOf(source.path to edited)), labeled).labels.isEmpty())
    }

    @Test fun `generator reads the project with the given tools and keeps the reason`() =
        runBlockingWithTimeout {
            val sites = constructSiteSources(report, mapOf(source.path to source))
            var topics = ReviewTopics(sites)
            val reads = mutableListOf<String>()
            val reader =
                object : ChatTool {
                    override val definition = LlmTool("read_file", "Read", JsonParser.parseString("""{"type":"object"}""").asJsonObject)

                    override suspend fun call(arguments: JsonObject): String {
                        reads += arguments["path"].asString
                        return "class IOFailure"
                    }
                }
            val reasons = HashMap<String, String>()
            var calls = 0
            val run =
                constructTopicGenerator({ request ->
                    calls++
                    val input =
                        request.messages
                            .firstOrNull { it.role == dev.insight.llm.LlmRole.USER }
                            ?.content
                            .orEmpty()
                    if (request.messages.last().role != dev.insight.llm.LlmRole.TOOL) {
                        assertTrue(request.tools.any { it.name == "read_file" })
                        assertTrue(input.contains("catch (IOException)") || input.contains("throw IllegalStateException"))
                        Completion(
                            "",
                            toolCalls =
                                listOf(
                                    LlmToolCall(
                                        "r$calls",
                                        "read_file",
                                        JsonParser.parseString("""{"path":"src/a/Other.kt"}""").asJsonObject,
                                    ),
                                ),
                        )
                    } else {
                        Completion("""{"topic":"Log and continue > I/O > Settings","reason":"Logs and goes on."}""")
                    }
                }, listOf(reader), system = "classify").run(
                    topics,
                    "",
                    { path, label -> topics.assign(path, label).also { topics = it } },
                    onAnswer = { path, answer -> constructTopicReason(answer)?.let { reasons[path] = it } },
                )
            assertTrue(run.topics.complete)
            assertEquals(listOf("src/a/Other.kt", "src/a/Other.kt"), reads)
            assertEquals(
                setOf("Log and continue > I/O > Settings"),
                run.topics.labels.values
                    .toSet(),
            )
            assertEquals("Logs and goes on.", reasons[sites[1].path])
            val summaries = constructTopicReasons(sites, reasons)
            assertEquals("Logs and goes on.", summaries.fileTexts[sites[0].path])
            assertFalse(topicOutline(run.topics).nodes.isEmpty())
        }

    @Test fun `system prompt renders`() {
        assertTrue(CONSTRUCT_TOPIC_SYSTEM.contains("read_file"))
        assertFalse(CONSTRUCT_TOPIC_SYSTEM.contains("{{"))
    }
}
