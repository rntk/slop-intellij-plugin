package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewAtoms
import dev.insight.review.Summary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomRunPlanTest {
    private val a = CodeFile("a.txt", "/src/a.txt", "one\ntwo")
    private val b = CodeFile("b.txt", "/src/b.txt", "three\nfour")
    private val unitsA = units(a)
    private val unitsB = units(b)

    private fun units(file: CodeFile) = sourceAtoms(listOf(AtomSourceFile(file.path, file.text, null))).map { AtomUnit.of(listOf(it)) }

    private fun summarized(vararg units: AtomUnit) = units.associate { it.id to Summary.plain("Summary of ${it.path}.") }

    private fun stored(
        summaries: AtomSummaries,
        vararg files: CodeFile,
    ) = ReviewAtoms().apply { save(summaries, files.associate { it.path to it.fingerprint }) }

    @Test fun `first run extracts every file and plans nothing`() {
        val plan = AtomRunPlan.of(listOf(a, b), ReviewAtoms(), fresh = false)

        assertNull(plan.previous)
        assertNull(plan.planned)
        assertEquals(listOf(a, b), plan.unplanned)
        assertTrue(plan.missing.isEmpty())
        assertTrue(plan.isIdle(emptyList()))
        assertEquals(0, plan.idleBatch()!!.units.size)
    }

    @Test fun `resumes unchanged files and extracts only the changed one`() {
        val saved = AtomSummaries(unitsA + unitsB, summarized(*unitsA.toTypedArray()))
        val editedB = CodeFile(b.path, b.absolutePath, "three\nfive")
        val plan = AtomRunPlan.of(listOf(a, editedB), stored(saved, a, b), fresh = false)

        assertSame(saved, plan.previous)
        assertEquals(unitsA, plan.plannedUnits)
        assertEquals(listOf(editedB), plan.unplanned)
        assertTrue(plan.missing.isEmpty())
        assertSame(plan.planned, plan.idleBatch())
    }

    @Test fun `a fully planned run is idle only while no unit is missing`() {
        val plan =
            AtomRunPlan.of(
                listOf(a, b),
                stored(AtomSummaries(unitsA + unitsB, summarized(*unitsA.toTypedArray())), a, b),
                fresh = false,
            )

        assertTrue(plan.unplanned.isEmpty())
        assertEquals(unitsB, plan.missing)
        assertFalse(plan.isIdle(emptyList()))
        assertNull(plan.idleBatch())
        assertEquals(estimateUnitSummaryRequests(unitsB), plan.estimateRequests(emptyList(), withDecisions = false))
    }

    @Test fun `regenerate ignores stored summaries and holds back batches until the first summary`() {
        val stored = stored(AtomSummaries(unitsA, summarized(*unitsA.toTypedArray())), a)
        val plan = AtomRunPlan.of(listOf(a), stored, fresh = true)

        assertNull(plan.previous)
        assertNull(plan.planned)
        assertEquals(listOf(a), plan.unplanned)
        assertTrue(plan.holdsBack(AtomSummaries(unitsA)))
        assertFalse(plan.holdsBack(AtomSummaries(emptyList())))
        assertFalse(plan.holdsBack(AtomSummaries(unitsA, summarized(*unitsA.toTypedArray()))))
        assertFalse(AtomRunPlan.of(listOf(a), stored, fresh = false).holdsBack(AtomSummaries(unitsA)))
    }

    @Test fun `changed files are those whose summary count differs from the last save`() {
        val plan = AtomRunPlan.of(listOf(a, b), stored(AtomSummaries(unitsA, summarized(*unitsA.toTypedArray())), a), fresh = false)
        val first = AtomSummaries(unitsA + unitsB, summarized(*unitsA.toTypedArray()))

        // b was never saved, so even an empty batch records it; a keeps its planned count.
        assertEquals(setOf(b.path), plan.changedFiles(first))
        plan.saved(first, setOf(b.path))
        assertTrue(plan.changedFiles(first).isEmpty())

        val second = AtomSummaries(unitsA + unitsB, summarized(*unitsB.toTypedArray())) // a lost its summary
        assertEquals(setOf(a.path, b.path), plan.changedFiles(second))
        plan.saved(second, setOf(b.path))
        assertEquals(setOf(a.path), plan.changedFiles(second))
    }

    @Test fun `outcome message reports the error, else the first warning and how many more`() {
        fun result(
            error: String? = null,
            vararg warnings: String,
        ) = AtomSummaryResult(AtomDocument(AtomSummaries(emptyList())), 0, 0, warnings.toList(), error)

        assertNull(atomRunOutcomeMessage(result()))
        assertEquals("Some atoms are still missing: timeout", atomRunOutcomeMessage(result("timeout", "w1")))
        assertEquals("w1", atomRunOutcomeMessage(result(null, "w1")))
        assertEquals("w1 (+2 more)", atomRunOutcomeMessage(result(null, "w1", "w2", "w3")))
    }
}
