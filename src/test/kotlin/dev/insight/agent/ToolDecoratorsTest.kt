package dev.insight.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.llm.LlmTool
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ToolDecoratorsTest {
    private fun args(json: String) = JsonParser.parseString(json).asJsonObject

    private class SourceTool(
        var result: String,
    ) : ChatTool {
        override val definition =
            LlmTool(
                "source",
                "Source",
                JsonObject().apply {
                    add("properties", JsonObject().apply { add("end_line", JsonObject()) })
                },
            )

        override suspend fun call(arguments: JsonObject): String {
            if (arguments.has("fail")) throw ToolInputException("failed")
            return result
        }
    }

    @Test fun `limited tools share one allowance and failed calls cost nothing`() =
        runBlockingWithTimeout {
            val allowance = CallAllowance(2, "No more.")
            val first = LimitedTool(SourceTool("one"), allowance)
            val second = LimitedTool(SourceTool("two"), allowance)
            assertEquals("one", first.call(JsonObject()))
            assertThrows(ToolInputException::class.java) { runBlockingWithTimeout { second.call(args("""{"fail":true}""")) } }
            assertEquals(1, allowance.used)
            assertEquals("two", second.call(JsonObject()))
            val error = assertThrows(ToolInputException::class.java) { runBlockingWithTimeout { first.call(JsonObject()) } }
            assertEquals("No more.", error.message)
            assertEquals(2, allowance.used)
        }

    @Test fun `clipped tools cut long results with a note and pass short ones through`() =
        runBlockingWithTimeout {
            val tool = SourceTool("short")
            val clipped = ClippedTool(tool, 10, "delegate broader reads")
            assertEquals("short", clipped.call(JsonObject()))
            tool.result = "x".repeat(25)
            assertEquals("x".repeat(10) + "\n[Cut at 10 characters; delegate broader reads.]", clipped.call(JsonObject()))
            assertEquals("source", clipped.definition.name)
        }
}
