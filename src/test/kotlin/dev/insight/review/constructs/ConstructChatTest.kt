package dev.insight.review.constructs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.llm.Completion
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructChatTest {
    private val longText = (1..120).joinToString("\n") { "val line$it = $it" }
    private val firstRange =
        ConstructRange(
            startLine = 60,
            endLine = 64,
            kind = ConstructKind.TRY_CATCH,
            label = "catch (IOException)",
            summary = "try { read() } catch (IOException e) {}",
        )
    private val secondRange =
        ConstructRange(
            startLine = 95,
            endLine = 95,
            kind = ConstructKind.THROW_RAISE,
            label = "throw IllegalStateException",
            summary = "throw IllegalStateException()",
        )
    private val file = FileConstructs("src/demo/Service.kt", "/p/src/demo/Service.kt", listOf(firstRange, secondRange))
    private val source = CodeFile(file.path, file.absolutePath, longText)

    @Test fun `occurrence prompt includes metadata, file head, marked snippet, other occurrences, and read_file hint`() {
        val prompt =
            constructChatPrompt(
                ConstructChatTarget(ConstructChatScope.Occurrence(file, firstRange), source, isDiff = false),
                Prompts.BUNDLED,
            )
        assertTrue(prompt.contains("scope: construct occurrence"))
        assertTrue(prompt.contains("path: src/demo/Service.kt"))
        assertTrue(prompt.contains("review_mode: code review"))
        assertTrue(prompt.contains("construct: Try / Catch: catch (IOException)"))
        assertTrue(prompt.contains("lines: 60-64"))
        assertTrue(prompt.contains("file_lines: 120"))
        assertTrue(prompt.contains("L95 [Throw / Raise: throw IllegalStateException]"))
        assertTrue(prompt.contains("lines 1-30"))
        assertTrue(prompt.contains("   1 | val line1 = 1"))
        assertTrue(prompt.contains("lines 35-89"))
        assertTrue(prompt.contains("> 60 | val line60 = 60"))
        assertTrue(prompt.contains("> 64 | val line64 = 64"))
        assertTrue(prompt.contains("  35 | val line35 = 35"))
        assertTrue(prompt.contains("call read_file with path \"src/demo/Service.kt\""))
    }

    @Test fun `occurrence prompt in diff mode includes side and touches_diff with before-side text`() {
        val beforeRange =
            ConstructRange(
                startLine = 2,
                endLine = 2,
                kind = ConstructKind.TRY_CATCH,
                label = "catch (Exception)",
                summary = "old handler",
                side = ConstructSide.BEFORE,
                inDiff = true,
            )
        val diffFile = FileConstructs("src/demo/Legacy.kt", "/p/src/demo/Legacy.kt", listOf(beforeRange))
        val reviewFile =
            ReviewFile(
                path = diffFile.path,
                absolutePath = diffFile.absolutePath,
                previousPath = null,
                status = "modified",
                patch = "",
                fingerprint = "fp",
                before = "fun old() {\n    try { a() } catch (e: Exception) {}\n}\n",
                after = "fun old() {\n    a()\n}\n",
            )
        val prompt =
            constructChatPrompt(
                ConstructChatTarget(ConstructChatScope.Occurrence(diffFile, beforeRange), reviewFile, isDiff = true),
                Prompts.BUNDLED,
            )
        assertTrue(prompt.contains("review_mode: diff"))
        assertTrue(prompt.contains("side: BEFORE (removed/old version)"))
        assertTrue(prompt.contains("touches_diff: true"))
        assertTrue(prompt.contains(">  2 |     try { a() } catch (e: Exception) {}"))
        assertFalse(prompt.contains("call read_file"))
    }

    @Test fun `file prompt pins full file when within budget and truncates with continuation hint when larger`() {
        val fullPrompt = constructChatPrompt(ConstructChatTarget(ConstructChatScope.File(file), source, isDiff = false), Prompts.BUNDLED)
        assertTrue(fullPrompt.contains("scope: file"))
        assertTrue(fullPrompt.contains("construct_occurrences (2):"))
        assertTrue(fullPrompt.contains("Source (lines 1-120 of 120):"))
        assertFalse(fullPrompt.contains("Source continues at line"))

        val truncatedPrompt =
            constructChatPrompt(
                ConstructChatTarget(ConstructChatScope.File(file), source, isDiff = false),
                Prompts.BUNDLED,
                maxSourceChars = 350,
            )
        assertTrue(truncatedPrompt.contains("Source continues at line"))
        assertTrue(truncatedPrompt.contains("call read_file with path \"src/demo/Service.kt\" and start_line"))
    }

    @Test fun `prompt falls back to read_file hint when source text is unavailable`() {
        val occPrompt =
            constructChatPrompt(
                ConstructChatTarget(ConstructChatScope.Occurrence(file, firstRange), source = null, isDiff = false),
                Prompts.BUNDLED,
            )
        assertTrue(occPrompt.contains("Source text unavailable in snapshot; use read_file with path \"src/demo/Service.kt\""))

        val filePrompt =
            constructChatPrompt(ConstructChatTarget(ConstructChatScope.File(file), source = null, isDiff = false), Prompts.BUNDLED)
        assertTrue(filePrompt.contains("Source text unavailable in snapshot; use read_file with path \"src/demo/Service.kt\""))
    }

    @Test fun `backend passes pinned snippet and extends context via list_files and read_file tools`() =
        runBlockingWithTimeout {
            val listTool =
                object : ChatTool {
                    override val definition =
                        LlmTool("list_files", "List project files", JsonParser.parseString("""{"type":"object"}""").asJsonObject)

                    override suspend fun call(arguments: JsonObject): String = "src/demo/Service.kt\nsrc/demo/Helper.kt"
                }
            val readTool =
                object : ChatTool {
                    override val definition =
                        LlmTool("read_file", "Read project file", JsonParser.parseString("""{"type":"object"}""").asJsonObject)

                    override suspend fun call(arguments: JsonObject): String =
                        if (arguments["path"]?.asString == "src/demo/Helper.kt") {
                            "1| fun read(): String = throw IOException(\"boom\")"
                        } else {
                            "not found"
                        }
                }

            val toolEvents = mutableListOf<ToolCallEvent>()
            var round = 0
            val backend =
                constructChatBackend(
                    target = ConstructChatTarget(ConstructChatScope.Occurrence(file, firstRange), source, isDiff = false),
                    complete = { request ->
                        round++
                        val system = request.messages.first { it.role == LlmRole.SYSTEM }.content
                        assertTrue(system.contains("src/demo/Service.kt"))
                        assertTrue(system.contains("> 60 | val line60 = 60"))
                        assertTrue(request.tools.any { it.name == "list_files" })
                        assertTrue(request.tools.any { it.name == "read_file" })
                        when (round) {
                            1 -> Completion("", toolCalls = listOf(LlmToolCall("c1", "list_files", JsonObject())))
                            2 ->
                                Completion(
                                    "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall(
                                                "c2",
                                                "read_file",
                                                JsonParser.parseString("""{"path":"src/demo/Helper.kt"}""").asJsonObject,
                                            ),
                                        ),
                                )
                            else ->
                                Completion(
                                    "`read()` in `src/demo/Helper.kt:1` throws `IOException`, which is caught at `src/demo/Service.kt:60`.",
                                )
                        }
                    },
                    tools = listOf(listTool, readTool),
                    prompts = Prompts.BUNDLED,
                )

            backend.reply(listOf(ChatMessage(ChatRole.USER, "What throws IOException here?"))) { toolEvents += it }
            assertEquals(listOf("list_files", "read_file"), toolEvents.map { it.name })
        }
}
