package dev.insight.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class JsonSchemasTest {
    @Test fun `generative objects retain required fields and open object default`() {
        val schema = JsonSchemas.obj("name" to JsonSchemas.string(), "count" to JsonSchemas.integer())
        assertEquals(listOf("name", "count"), schema.getAsJsonArray("required").map { it.asString })
        assertFalse(schema.has("additionalProperties"))
        val closed = JsonSchemas.obj("name" to JsonSchemas.string(), required = emptyList(), additionalProperties = false)
        assertEquals(0, closed.getAsJsonArray("required").size())
        assertFalse(closed["additionalProperties"].asBoolean)
    }

    @Test fun `reusing a schema does not share mutable children`() {
        val item = JsonSchemas.obj("name" to JsonSchemas.string())
        val array = JsonSchemas.array(item)
        val first = JsonSchemas.obj("items" to array)
        val second = JsonSchemas.obj("items" to array)
        item.getAsJsonObject("properties").addProperty("extra", true)
        first.getAsJsonObject("properties").getAsJsonObject("items").addProperty("maxItems", 1)
        assertFalse(array.getAsJsonObject("items").getAsJsonObject("properties").has("extra"))
        assertFalse(second.getAsJsonObject("properties").getAsJsonObject("items").has("maxItems"))
    }
}
