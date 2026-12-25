package dev.insight.linkedtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ByteBudgetCacheTest {
    private fun cache(
        maxBytes: Long,
        maxEntries: Int = 10,
    ) = ByteBudgetCache<String, String>(maxBytes, maxEntries) { _, value -> value.length.toLong() }

    @Test
    fun `byte budget evicts the least recently used entries`() {
        val cache = cache(maxBytes = 10)
        cache["a"] = "1234"
        cache["b"] = "1234"
        assertEquals("1234", cache["a"])
        cache["c"] = "123456"
        assertNull(cache["b"])
        assertEquals("1234", cache["a"])
        assertEquals("123456", cache["c"])
    }

    @Test
    fun `entry count is bounded too`() {
        val cache = cache(maxBytes = 100, maxEntries = 2)
        listOf("a", "b", "c").forEach { cache[it] = it }
        assertNull(cache["a"])
        assertEquals("c", cache["c"])
    }

    @Test
    fun `replacing and clearing give their bytes back`() {
        val cache = cache(maxBytes = 10)
        cache["a"] = "12345678"
        cache["a"] = "12"
        cache["b"] = "12345678"
        assertEquals("12", cache["a"])
        cache["a"] = "12345678901"
        assertNull(cache["a"])
        assertEquals("12345678", cache["b"])
        cache.clear()
        cache["c"] = "1234567890"
        assertEquals("1234567890", cache["c"])
    }
}
