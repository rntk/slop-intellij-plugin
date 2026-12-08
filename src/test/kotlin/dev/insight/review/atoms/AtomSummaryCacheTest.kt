package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewAtoms
import dev.insight.review.ReviewDiskCache
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource.Rows
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AtomSummaryCacheTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun cache(mode: String = "code") = AtomSummaryCache(ReviewDiskCache(temp.root.toPath()), mode)

    @Test fun `reopens a partial source plan and its citations while a changed file misses`() =
        runBlockingWithTimeout {
            val source = CodeFile("main.kt", "/src/main.kt", "fun first() = 1\n\nfun second() = 2\n")
            val empty = CodeFile("empty.kt", "/src/empty.kt", "\n")
            val declarations = listOf(AtomDeclaration("first", "function", 1..1), AtomDeclaration("second", "function", 3..3))
            val units = sourceAtoms(listOf(AtomSourceFile(source.path, source.text, declarations))).map { AtomUnit.of(listOf(it)) }
            val summary = Summary(listOf(SummarySegment("Returns one.", listOf(Rows(1, 1)))))
            val partial = AtomSummaries(units, mapOf(units.first().id to summary))
            cache().save(listOf(source, empty), mapOf(source.path to partial, empty.path to AtomSummaries(emptyList())))

            val view = ReviewAtoms(cache())
            assertTrue(view.restore(listOf(empty)) { true })
            assertTrue(view.restore(listOf(source)) { true })
            val reopened = view.shownFor(listOf(source, empty))!!
            assertTrue(view.covers(listOf(source, empty)))
            assertEquals(units, reopened.units)
            assertEquals(listOf(units.last()), reopened.missing())
            assertEquals(summary, reopened.summary(units.first().id))
            assertEquals("fun first() = 1", AtomDocument(reopened).evidence(units.first().id, 0)?.text)

            val edited = CodeFile(source.path, source.absolutePath, source.text.replace("= 2", "= 3"))
            assertFalse(view.covers(listOf(edited)))
            assertTrue(cache().restore(listOf(edited)).isEmpty())
            assertTrue(cache("diff").restore(listOf(source)).isEmpty())
        }

    @Test fun `an interrupted regeneration leaves the complete saved file available`() =
        runBlockingWithTimeout {
            val source = CodeFile("a.txt", "/src/a.txt", "one\ntwo")
            val units = sourceAtoms(listOf(AtomSourceFile(source.path, source.text, null))).map { AtomUnit.of(listOf(it)) }
            val complete = AtomSummaries(units, mapOf(units.single().id to Summary.plain("Describes both lines.")))
            val disk = cache()
            disk.save(listOf(source), mapOf(source.path to complete))
            disk.save(listOf(source), mapOf(source.path to AtomSummaries(units)))

            val reopened = cache().restore(listOf(source)).getValue(source.path)
            assertTrue(reopened.complete)
            assertEquals(complete.summary(units.single().id), reopened.summary(units.single().id))
        }
}
