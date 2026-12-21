package dev.insight.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SortingTest {
    @Test
    fun `sorts stably and computes each key once`() {
        var calls = 0
        val items = listOf("b2", "a1", "c3", "a0", "b1")
        val sorted =
            items.sortedByKeyOnce {
                calls++
                it.first()
            }
        assertEquals(listOf("a1", "a0", "b2", "b1", "c3"), sorted)
        assertEquals(items.size, calls)
    }
}
