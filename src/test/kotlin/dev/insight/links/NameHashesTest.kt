package dev.insight.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NameHashesTest {
    @Test
    fun `membership matches the collected names`() {
        val names = NameHashes.of(listOf("Worker", "runJob", "retryCount", "Worker", "ü名前"))
        assertEquals(4, names.size)
        for (name in listOf("Worker", "runJob", "retryCount", "ü名前")) assertTrue(name, name in names)
        for (name in listOf("worker", "runjob", "", "Work", "Workers")) assertFalse(name, name in names)
    }

    @Test
    fun `equal name sets are equal regardless of order and duplicates`() {
        assertEquals(NameHashes.of(listOf("a", "b", "c")), NameHashes.of(listOf("c", "a", "b", "a")))
        assertNotEquals(NameHashes.of(listOf("a", "b")), NameHashes.of(listOf("a", "b", "c")))
    }

    @Test
    fun `builder grows past its initial capacity`() {
        val all = (0 until 5_000).map { "name$it" }
        val names = NameHashes.of(all)
        assertEquals(5_000, names.size)
        assertTrue(all.all { it in names })
        assertFalse("name5000" in names)
    }

    @Test
    fun `empty set holds nothing`() {
        val names = NameHashes.of(emptyList())
        assertTrue(names.isEmpty())
        assertFalse("x" in names)
    }
}
