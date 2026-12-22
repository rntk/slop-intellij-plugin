package dev.insight.review.ui

import dev.insight.review.ReportProjectIndex
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ExtendedReportIndexesTest {
    private val base = ReportProjectIndex(files = listOf("src/A.kt", "src/B.kt"))

    @Test
    fun `texts with the same missing files share one extended copy of the index`() {
        val indexes = ExtendedReportIndexes()
        val missing = listOf("gen/C.kt", "gen/D.kt")

        val first = indexes.of(base, missing)

        assertNotSame(base, first)
        assertSame(first, indexes.of(base, missing.toList()))
    }

    @Test
    fun `no missing files keeps the base index`() {
        assertSame(base, ExtendedReportIndexes().of(base, emptyList()))
    }

    @Test
    fun `publishing a different base drops copies even without a missing file lookup`() {
        val indexes = ExtendedReportIndexes()
        val missing = listOf("gen/C.kt")
        val old = indexes.of(base, missing)

        indexes.setBase(base)
        assertSame(old, indexes.of(base, missing))

        indexes.setBase(ReportProjectIndex())
        indexes.setBase(base)
        assertNotSame(old, indexes.of(base, missing))
    }

    @Test
    fun `a new base index is extended again`() {
        val indexes = ExtendedReportIndexes()
        val missing = listOf("gen/C.kt")
        val old = indexes.of(base, missing)
        val next = ReportProjectIndex(files = listOf("src/A.kt"))

        val extended = indexes.of(next, missing)

        assertNotSame(old, extended)
        assertSame(extended, indexes.of(next, missing))
    }
}
