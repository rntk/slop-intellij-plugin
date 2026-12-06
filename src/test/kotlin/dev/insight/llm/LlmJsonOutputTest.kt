package dev.insight.llm

import com.google.gson.JsonParser
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LlmJsonOutputTest {
    private val requests = mutableListOf<CompletionRequest>()

    private fun replies(vararg replies: () -> Completion): suspend (CompletionRequest) -> Completion =
        { request ->
            requests += request
            replies[minOf(requests.size - 1, replies.size - 1)]()
        }

    private val schema = JsonParser.parseString("""{"type":"object"}""").asJsonObject

    @Test fun `parses fenced JSON and sends the schema as response format`() =
        runBlockingWithTimeout {
            val result = completeJson(replies({ Completion("Here:\n```json\n{\"a\": 1}\n```") }), "sys", "user", schema, 1000)
            assertEquals(1, result["a"].asInt)
            val request = requests.single()
            assertEquals("json_schema", request.responseFormat!!["type"].asString)
            assertEquals(schema, request.responseFormat.getAsJsonObject("json_schema")["schema"])
            assertEquals(listOf("sys", "user"), request.messages.map { it.content })
            assertEquals(10_000, request.maxTokens)
        }

    @Test fun `asks for any JSON object without a schema`() =
        runBlockingWithTimeout {
            completeJson(replies({ Completion("{}") }), "s", "u", null, 100)
            assertEquals("""{"type":"json_object"}""", requests.single().responseFormat.toString())
        }

    @Test fun `retains budgets above the default`() =
        runBlockingWithTimeout {
            completeJson(replies({ Completion("{}") }), "s", "u", null, 15_000)
            assertEquals(15_000, requests.single().maxTokens)
        }

    @Test fun `retries garbage once and doubles the budget after truncation`() =
        runBlockingWithTimeout {
            assertEquals(
                2,
                completeJson(replies({ Completion("no json here") }, { Completion("{\"b\":2}") }), "s", "u", null, 500)["b"].asInt,
            )
            requests.clear()
            completeJson(
                replies({ Completion("{\"b\":", finishReason = FinishReason.TRUNCATED) }, { Completion("{}") }),
                "s",
                "u",
                null,
                500,
            )
            assertEquals(listOf(10_000, 20_000), requests.map { it.maxTokens })
            requests.clear()
            completeJson(
                replies({ throw LlmTruncatedException("LLM response was truncated at the output-token limit") }, { Completion("{}") }),
                "s",
                "u",
                null,
                500,
            )
            assertEquals(listOf(10_000, 20_000), requests.map { it.maxTokens })
        }

    @Test fun `fails clearly after the retry, and does not retry HTTP errors`() =
        runBlockingWithTimeout {
            val error =
                try {
                    completeJson(replies({ Completion("[1, 2]") }), "s", "u", null, 100)
                    null
                } catch (e: IOException) {
                    e
                }
            assertTrue(error!!.message!!.contains("No JSON object after 4 attempts"))
            assertEquals(4, requests.size)
            requests.clear()
            assertThrows(LlmApiException::class.java) {
                runBlockingWithTimeout { completeJson(replies({ throw LlmApiException(400, "context", null) }), "s", "u", null, 100) }
            }
            assertEquals(1, requests.size)
        }

    @Test fun `lenient parsing ignores surrounding text and rejects non-objects`() {
        assertEquals(1, parseJsonObjectLeniently("Sure! {\"x\": {\"y\": 1}} done")!!.getAsJsonObject("x")["y"].asInt)
        assertNull(parseJsonObjectLeniently("nothing"))
        assertNull(parseJsonObjectLeniently("{\"x\": "))
        assertNull(parseJsonObjectLeniently("} {"))
    }

    @Test fun `local context rejection is an IOException and is never retried`() =
        runBlockingWithTimeout {
            val expected = LlmContextLimitException("configured window is too small")
            val error =
                try {
                    completeJson(replies({ throw expected }), "s", "u", null, 100)
                    null
                } catch (e: IOException) {
                    e
                }
            assertSame(expected, error)
            assertEquals(1, requests.size)
        }

    @Test fun `context rejection after truncation stops budget growth immediately`() =
        runBlockingWithTimeout {
            val expected = LlmContextLimitException("configured window is too small")
            val error =
                try {
                    completeJson(
                        replies(
                            { Completion("{", finishReason = FinishReason.TRUNCATED) },
                            { throw LlmTruncatedException("truncated") },
                            { throw expected },
                        ),
                        "s",
                        "u",
                        null,
                        100,
                    )
                    null
                } catch (e: IOException) {
                    e
                }
            assertSame(expected, error)
            assertEquals(listOf(10_000, 20_000, 40_000), requests.map { it.maxTokens })
        }
}
