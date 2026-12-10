package dev.insight.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class BatchingTest {
    @Test fun `batches close at the count or weight limit and an oversized item stands alone`() {
        val batches = packBatches(listOf(3, 3, 3, 3, 9, 1, 1), maxCount = 3, maxWeight = 8) { it }

        assertEquals(listOf(listOf(3, 3), listOf(3, 3), listOf(9), listOf(1, 1)), batches)
    }

    @Test fun `no items yield no batches`() {
        assertEquals(emptyList<List<Int>>(), packBatches(emptyList<Int>(), maxCount = 2, maxWeight = 10) { it })
    }
}
