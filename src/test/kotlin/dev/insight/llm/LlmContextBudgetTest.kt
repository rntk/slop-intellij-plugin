package dev.insight.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LlmContextBudgetTest {
    @Test fun `DeepSeek fits a large response schema into the compact request budget`() {
        val model = "deepseek-chat"
        val outputTokens = 100
        val schema = JsonSchemas.obj("value" to JsonSchemas.string(description = "x".repeat(10_000)))
        val format =
            JsonObject().apply {
                addProperty("type", "json_schema")
                add("json_schema", JsonObject().apply { add("schema", schema) })
            }
        val request = CompletionRequest(listOf(LlmMessage.user("Return a JSON object.")), responseFormat = format)
        val configured = request.copy(maxTokens = outputTokens)
        val body = DeepSeekClient.encodeRequest(configured, model)
        assertEquals(
            JsonParser.parseString("""{"type":"json_object"}"""),
            JsonParser.parseString(body).asJsonObject["response_format"],
        )
        val context = (body.length + 3) / 4 + outputTokens
        val configuration =
            LlmConfiguration(LlmProvider.DEEPSEEK, model = model, maxOutputTokens = outputTokens, contextWindowTokens = context)

        assertEquals(configured, configuration.prepareRequest(request))
        val fitting = request.copy(fitOutputToContext = true)
        assertEquals(outputTokens, configuration.prepareRequest(fitting).maxTokens)
        assertThrows(LlmContextLimitException::class.java) {
            configuration.copy(contextWindowTokens = context - 1).prepareRequest(request)
        }
    }
}
