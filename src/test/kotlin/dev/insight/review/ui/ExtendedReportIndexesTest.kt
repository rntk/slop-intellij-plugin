package dev.insight.review.ui

import dev.insight.codereview.DeepTopicSource
import dev.insight.review.RadarSymbolKind
import dev.insight.review.ReportProjectIndex
import dev.insight.review.ReviewSource
import org.junit.Assert.assertEquals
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

    @Test
    fun `a declaration links against its file, not its entry key`() {
        val source: ReviewSource =
            DeepTopicSource(
                path = "src/A.kt#A.run:3",
                filePath = "src/A.kt",
                absolutePath = "/root/src/A.kt",
                qualifiedName = "A.run",
                symbolKind = RadarSymbolKind.FUNCTION,
                lines = 3..5,
                fileText = null,
                text = "",
                symbolCounts = null,
                fingerprint = "a",
            )

        assertEquals("src/A.kt", source.filePath)
    }
}
