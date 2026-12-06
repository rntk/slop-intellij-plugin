package dev.insight.apilog

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.insight.core.ApiExchange
import dev.insight.core.ApiTrafficLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ApiLogValueTest {
    @Test fun `decodes embedded objects and arrays recursively`() {
        val root = ApiLogValue("body", JsonPrimitive("""{"content":"[{\"message\":\"hello\\nworld\"}]"}"""))
        assertTrue(root.decoded)
        val content = root.children().single()
        assertTrue(content.decoded)
        assertEquals("content (decoded JSON) · Array · 1 items", content.title)
        assertEquals(
            "hello\nworld",
            content
                .children()
                .single()
                .children()
                .single()
                .text,
        )
    }

    @Test fun `preserves invalid JSON plain text and scalar types`() {
        for (text in listOf("{invalid}", "[broken]", "hello\nworld", "123", "null", "")) {
            val value = ApiLogValue("text", JsonPrimitive(text))
            assertFalse(value.decoded)
            assertFalse(value.expandable)
            assertEquals(text, value.text)
        }
        val root = ApiLogValue("body", JsonParser.parseString("""[null,true,42,{},[]]"""))
        assertEquals(listOf("null", "true", "42", "{}", "[]"), root.children().map { it.text })
        assertTrue(root.children().last().expandable)
        assertTrue(
            root
                .children()
                .last()
                .children()
                .isEmpty(),
        )
    }

    @Test fun `prepareExchangeView builds structured and pretty raw text for each part`() {
        val exchange =
            ApiExchange(
                id = 7L,
                api = "LLM",
                startedAt = Instant.parse("2026-11-30T05:00:00Z"),
                method = "POST",
                url = "https://api.example.com/v1/messages",
                attempt = 1,
                requestHeaders = mapOf("Content-Type" to "application/json", "Authorization" to "Bearer <redacted>"),
                requestBody = """{"prompt":"hi"}""",
                durationMs = 42L,
                status = 502,
                responseHeaders = mapOf("X-Trace" to "abc"),
                responseBody = """{"error":"bad gateway"}""",
                error = "IOException: upstream failed",
            )

        val full = prepareExchangeView(exchange, ApiLogPart.EXCHANGE)
        assertEquals(ApiTrafficLog.toJson(exchange), full.structured)
        assertEquals(ApiTrafficLog.toText(exchange), full.rawText)

        val request = prepareExchangeView(exchange, ApiLogPart.REQUEST)
        val requestJson = request.structured.asJsonObject
        assertEquals("POST", requestJson["method"].asString)
        assertEquals("https://api.example.com/v1/messages", requestJson["url"].asString)
        assertTrue(request.rawText.startsWith("POST https://api.example.com/v1/messages"))
        assertTrue(request.rawText.contains("Authorization: Bearer <redacted>"))
        assertTrue(request.rawText.contains("{\n  \"prompt\": \"hi\"\n}"))

        val response = prepareExchangeView(exchange, ApiLogPart.RESPONSE)
        val responseJson = response.structured.asJsonObject
        assertEquals(502, responseJson.getAsJsonObject("response")["status"].asInt)
        assertEquals("IOException: upstream failed", responseJson["error"].asString)
        assertTrue(response.rawText.contains("HTTP 502"))
        assertTrue(response.rawText.contains("X-Trace: abc"))
        assertTrue(response.rawText.contains("Error: IOException: upstream failed"))
        assertTrue(response.rawText.contains("{\n  \"error\": \"bad gateway\"\n}"))
    }
}
