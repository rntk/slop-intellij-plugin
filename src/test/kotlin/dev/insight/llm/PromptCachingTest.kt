package dev.insight.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptCachingTest {
    private fun anthropic(
        request: CompletionRequest,
        cachePrompt: Boolean = true,
    ): JsonObject = JsonParser.parseString(AnthropicJson.encode(request, "claude-sonnet-4-5", 1024, null, cachePrompt)).asJsonObject

    private fun breakpoints(body: JsonObject) = Regex("\"cache_control\"").findAll(body.toString()).count()

    private val ephemeral = JsonParser.parseString("""{"type":"ephemeral"}""")

    private val call = LlmToolCall("call_1", "read_file", JsonParser.parseString("""{"path":"a.kt"}""").asJsonObject)

    @Test fun `a continuing conversation marks the last message block and keeps at most four breakpoints`() {
        val request =
            CompletionRequest(
                listOf(
                    LlmMessage.system("Policy"),
                    LlmMessage.system("Digest"),
                    LlmMessage.user("Earlier question"),
                    LlmMessage.assistant("Earlier answer"),
                    LlmMessage.user("Question"),
                ),
                cacheConversation = true,
            )
        val body = anthropic(request)
        val messages = body.getAsJsonArray("messages").map { it.asJsonObject }
        // String content becomes a one-element text block array so it can carry the breakpoint.
        assertEquals(
            JsonParser.parseString("""[{"type":"text","text":"Question","cache_control":{"type":"ephemeral"}}]"""),
            messages.last()["content"],
        )
        assertEquals("Earlier answer", messages[1]["content"].asString)
        assertEquals(3, breakpoints(body))
        assertTrue(breakpoints(body) <= 4)
    }

    @Test fun `the breakpoint lands on the last tool result of a tool round`() {
        val body =
            anthropic(
                CompletionRequest(
                    listOf(
                        LlmMessage.system("Policy"),
                        LlmMessage.user("Question"),
                        LlmMessage.assistant("", listOf(call, call.copy(id = "call_2"))),
                        LlmMessage.tool("call_1", "one"),
                        LlmMessage.tool("call_2", "two"),
                    ),
                    cacheConversation = true,
                ),
            )
        val results =
            body
                .getAsJsonArray("messages")
                .last()
                .asJsonObject
                .getAsJsonArray("content")
                .map { it.asJsonObject }
        assertEquals(listOf("tool_result", "tool_result"), results.map { it["type"].asString })
        assertFalse(results[0].has("cache_control"))
        assertEquals(ephemeral, results[1]["cache_control"])
        assertEquals(2, breakpoints(body))
    }

    @Test fun `one-shot requests and disabled caching leave messages unmarked`() {
        val messages = listOf(LlmMessage.system("Policy"), LlmMessage.user("Question"))
        val oneShot = anthropic(CompletionRequest(messages))
        assertEquals("Question", oneShot.getAsJsonArray("messages")[0].asJsonObject["content"].asString)
        assertEquals(1, breakpoints(oneShot))
        val disabled = anthropic(CompletionRequest(messages, cacheConversation = true), cachePrompt = false)
        assertEquals(0, breakpoints(disabled))
        assertEquals("Question", disabled.getAsJsonArray("messages")[0].asJsonObject["content"].asString)
    }

    @Test fun `Anthropic sends each system message as its own block with the policy cached`() {
        val messages = listOf(LlmMessage.system("Policy"), LlmMessage.system("Digest"), LlmMessage.user("Question"))
        val system = anthropic(CompletionRequest(messages)).getAsJsonArray("system").map { it.asJsonObject }
        assertEquals(listOf("Policy", "Digest"), system.map { it["text"].asString })
        assertEquals(listOf(ephemeral, ephemeral), system.map { it["cache_control"] })
        // Without caching the system prompt stays one string, joined as before.
        assertEquals("Policy\n\nDigest", anthropic(CompletionRequest(messages), cachePrompt = false)["system"].asString)
    }

    @Test fun `OpenAI-compatible encoding joins consecutive system messages into the same text as one message`() {
        val split = listOf(LlmMessage.system("Policy"), LlmMessage.system("Digest"), LlmMessage.user("Question"))
        val joined = listOf(LlmMessage.system("Policy\n\nDigest"), LlmMessage.user("Question"))
        assertEquals(LlmJson.encode(CompletionRequest(joined), "m", true), LlmJson.encode(CompletionRequest(split), "m", true))
        assertEquals(
            OpenAiClient.encodeRequest(CompletionRequest(joined), "gpt-5", null, null),
            OpenAiClient.encodeRequest(CompletionRequest(split), "gpt-5", null, null),
        )
        assertEquals(
            DeepSeekClient.encodeRequest(CompletionRequest(joined), "deepseek-chat"),
            DeepSeekClient.encodeRequest(CompletionRequest(split), "deepseek-chat"),
        )
        // Only adjacent system messages merge; the flag itself is not sent.
        val body = JsonParser.parseString(LlmJson.encode(CompletionRequest(split, cacheConversation = true), "m", true)).asJsonObject
        assertEquals(listOf("system", "user"), body.getAsJsonArray("messages").map { it.asJsonObject["role"].asString })
    }
}
