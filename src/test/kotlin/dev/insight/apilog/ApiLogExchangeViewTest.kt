package dev.insight.apilog

import dev.insight.core.ApiExchange
import dev.insight.core.ApiTrafficLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ApiLogExchangeViewTest {
    private fun exchange(
        requestBody: String = "{}",
        status: Int? = 200,
        durationMs: Long? = 12,
        error: String? = null,
        responseBody: String? = "{\"ok\":true}",
    ) = ApiExchange(
        id = 7,
        api = "LLM",
        startedAt = Instant.parse("2024-01-01T00:00:00Z"),
        method = "POST",
        url = "https://example.test/v1",
        attempt = 0,
        requestHeaders = mapOf("Accept" to "json"),
        requestBody = requestBody,
        durationMs = durationMs,
        status = status,
        responseHeaders = mapOf("X-Id" to "1"),
        responseBody = responseBody,
        error = error,
    )

    @Test fun `outcome distinguishes pending failed and ok`() {
        assertEquals(ExchangeOutcome("…", ExchangeOutcomeStyle.PENDING), exchangeOutcome(exchange(durationMs = null, status = null)))
        assertEquals(ExchangeOutcome("500", ExchangeOutcomeStyle.FAILED), exchangeOutcome(exchange(status = 500)))
        assertEquals(ExchangeOutcome("ERR", ExchangeOutcomeStyle.FAILED), exchangeOutcome(exchange(status = null, error = "boom")))
        assertEquals(ExchangeOutcome("200", ExchangeOutcomeStyle.OK), exchangeOutcome(exchange()))
    }

    @Test fun `durations and sizes switch units`() {
        assertEquals("999 ms", formatDuration(999))
        assertEquals("1.5 s", formatDuration(1500).replace(',', '.'))
        assertEquals("1023 B", formatSize("x".repeat(1023)))
        assertEquals("1.0 KB", formatSize("x".repeat(1024)).replace(',', '.'))
    }

    @Test fun `summary describes messages or questions and is empty otherwise`() {
        val messages = """{"messages":[{"role":"user","content":"hi"},{"role":"assistant","content":"a\n  b"}]}"""
        assertEquals("2 msgs · assistant: a b", exchangeSummary(exchange(messages)))
        assertEquals("1 msgs", exchangeSummary(exchange("""{"messages":["x"]}""")))
        assertEquals("questions: a, b", exchangeSummary(exchange("""{"questions":{"a":1,"b":2}}""")))
        assertEquals("", exchangeSummary(exchange("""{"other":1}""")))
        assertEquals("", exchangeSummary(exchange("not json")))
        assertEquals("", exchangeSummary(exchange("[1]")))
    }

    @Test fun `summary skips other fields and non-text content`() {
        val body =
            """{"model":"m","tools":[{"name":"t","schema":{"type":"object"}}],""" +
                """"messages":[{"role":"user","content":"hi"},{"role":"tool","content":[{"type":"text"}],"extra":{"a":[1]}}]}"""
        assertEquals("2 msgs · tool: ", exchangeSummary(exchange(body)))
        assertEquals("1 msgs · user: true", exchangeSummary(exchange("""{"messages":[{"role":"user","content":true}]}""")))
        assertEquals("", exchangeSummary(exchange("""{"messages":"x"}""")))
        assertEquals("", exchangeSummary(exchange("""{"messages":[]} trailing""")))
        assertEquals("", exchangeSummary(exchange("""{"messages":[{"role":"user",""")))
    }

    @Test fun `summary is truncated to 120 characters`() {
        val body = """{"messages":[{"role":"user","content":"${"x".repeat(300)}"}]}"""
        val summary = exchangeSummary(exchange(body))
        assertEquals(120, summary.length)
        assertTrue(summary.endsWith("…"))
    }

    @Test fun `speed search text per part`() {
        val e = exchange("""{"questions":{"q":1}}""")
        assertEquals("#7 200 questions: q", speedSearchText(e, ApiLogPart.EXCHANGE))
        assertEquals("Request POST", speedSearchText(e, ApiLogPart.REQUEST))
        assertEquals("Response 200", speedSearchText(e, ApiLogPart.RESPONSE))
        val failed = exchange(status = null, error = "boom")
        assertEquals("#7 ERR ", speedSearchText(failed, ApiLogPart.EXCHANGE))
        assertEquals("Response boom", speedSearchText(failed, ApiLogPart.RESPONSE))
    }

    @Test fun `response detail lists the parts that exist`() {
        assertEquals("HTTP 200 · 11 B", responseDetail(exchange()))
        assertEquals("boom", responseDetail(exchange(status = null, responseBody = null, error = "boom")))
        assertEquals("", responseDetail(exchange(status = null, responseBody = null)))
    }

    @Test fun `request count label mentions failures only when present`() {
        assertEquals("3 requests", requestCountLabel(3, 0))
        assertEquals("3 requests, 2 failed", requestCountLabel(3, 2))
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

    @Test fun `summary cache parses each request once and follows body and pruning`() {
        var calls = 0
        val cache =
            ExchangeSummaryCache {
                calls++
                "s$calls"
            }
        val pending = exchange(requestBody = String(charArrayOf('{', '}')), durationMs = null, status = null)
        val done = pending.copy(durationMs = 5, status = 200)
        assertEquals("s1", cache(pending))
        assertEquals("s1", cache(done))
        assertEquals("s1", cache(done))
        assertEquals(1, calls)
        // A cleared log can reuse the id with another request.
        assertEquals("s2", cache(exchange(requestBody = String(charArrayOf('{', '}')))))
        cache.retain(emptyList())
        assertEquals(0, cache.size)
    }
}
