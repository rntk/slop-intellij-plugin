package dev.insight.review.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoreHistogramTest {
    @Test
    fun bucketsScoresAndKeepsOneInTheLastBucket() {
        val counts = scoreHistogram(listOf(0.0, 0.04, 0.05, 0.69, 0.7, 1.0, 1.4, -1.0), bins = 20)
        assertEquals(8, counts.sum())
        assertArrayEquals(intArrayOf(3, 1), counts.copyOfRange(0, 2))
        assertEquals(1, counts[13])
        assertEquals(1, counts[14])
        assertEquals(2, counts[19])
    }

    @Test
    fun emptyScoresGiveEmptyBuckets() {
        assertEquals(0, scoreHistogram(emptyList()).sum())
        assertEquals(0, scoreHistogram(listOf(Double.NaN)).sum())
    }

    @Test
    fun bucketsReachThresholdFromItsUpperEdge() {
        assertFalse(binReachesThreshold(13, 20, 70))
        assertTrue(binReachesThreshold(14, 20, 70))
        assertTrue(binReachesThreshold(13, 20, 68))
        assertTrue(binReachesThreshold(19, 20, 100))
    }

    @Test
    fun countsScoresAtOrAboveThreshold() {
        val scores = listOf(0.5, 0.7, 0.71, 0.99)
        assertEquals(3, countAtLeast(scores, 70))
        assertEquals(4, countAtLeast(scores, 0))
        assertEquals(0, countAtLeast(scores, 100))
    }

    @Test
    fun barHeightScalesAndKeepsSmallBucketsVisible() {
        assertEquals(0, histogramBarHeight(0, 10, 16))
        assertEquals(16, histogramBarHeight(10, 10, 16))
        assertEquals(8, histogramBarHeight(5, 10, 16))
        assertEquals(2, histogramBarHeight(1, 1000, 16))
    }
}
