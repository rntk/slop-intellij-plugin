package dev.insight.review

import com.intellij.testFramework.ApplicationRule
import dev.insight.codereview.CodeFile
import dev.insight.context.ContextScopeKind
import dev.insight.context.directoryScope
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.ui.atomScopeOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test

class ReviewAtomsTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    private fun unit(
        file: CodeFile,
        text: String,
        kind: AtomKind = AtomKind.FILE,
    ) = AtomUnit.of(listOf(ReviewAtom("${file.path}#1", file.path, kind, file.path, 1..1, text)))

    @Test
    fun `summaries show only for files unchanged since they were written`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("src/B.kt", "/repo/src/B.kt", "fun b() {}\n")
        val unitA = unit(a, "fun a() {}")
        val unitB = unit(b, "fun b() {}")
        val summary = Summary(listOf(SummarySegment("Does it.")))
        val atoms = ReviewAtoms()
        assertNull(atoms.shownFor(listOf(a, b)))
        val store = AtomSummaries(listOf(unitA, unitB), mapOf(unitA.id to summary, unitB.id to summary))
        atoms.save(store, mapOf(a.path to a.fingerprint, b.path to b.fingerprint))
        assertSame(store, atoms.shownFor(listOf(a, b)))
        val edited = CodeFile(b.path, b.absolutePath, "fun b() { changed() }\n")
        val shown = atoms.shownFor(listOf(a, edited))!!
        assertEquals(listOf(unitA.id), shown.units.map { it.id })
        assertEquals(summary, shown.summary(unitA.id))
    }

    @Test
    fun `a scope shows only its files and its runs keep the summaries of other files`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("lib/B.kt", "/repo/lib/B.kt", "fun b() {}\n")
        val unitA = unit(a, "fun a() {}")
        val unitB = unit(b, "fun b() {}")
        val summary = Summary(listOf(SummarySegment("Does it.")))
        val atoms = ReviewAtoms()
        val view = AtomViewState<CodeFile>()
        val files = listOf(a, b)
        assertSame(files, view.filesIn(files))

        view.scope = AtomScope("src/", emptySet(), "src")
        val scoped = view.filesIn(files)
        assertEquals(listOf(a), scoped)
        assertSame(scoped, view.filesIn(files))
        view.dropMemo()
        assertNotSame(scoped, view.filesIn(files))
        atoms.merge(AtomSummaries(listOf(unitA), mapOf(unitA.id to summary)), mapOf(a.path to a.fingerprint))
        assertTrue(atoms.isCompleteFor(scoped))
        assertFalse(atoms.covers(files))
        assertSame(atoms.shownFor(scoped), atoms.shownFor(scoped))

        view.scope = AtomScope(b.path, setOf(b.path))
        atoms.merge(AtomSummaries(listOf(unitB)), mapOf(b.path to b.fingerprint))
        view.scope = null
        val shown = atoms.shownFor(files)!!
        assertEquals(setOf(unitA.id, unitB.id), shown.units.map { it.id }.toSet())
        assertEquals(summary, shown.summary(unitA.id))
        assertEquals(listOf(unitB.id), shown.missing().map { it.id })
        assertTrue(atoms.covers(files))
    }

    @Test
    fun `files that left the snapshot are dropped`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("src/B.kt", "/repo/src/B.kt", "fun b() {}\n")
        val unitA = unit(a, "fun a() {}")
        val unitB = unit(b, "fun b() {}")
        val atoms = ReviewAtoms()
        val store = AtomSummaries(listOf(unitA, unitB))
        atoms.save(store, mapOf(a.path to a.fingerprint, b.path to b.fingerprint))

        atoms.retainPaths(setOf(a.path, b.path, "src/New.kt"))
        assertSame(store, atoms.summaries)
        atoms.retainPaths(setOf(a.path))
        assertEquals(listOf(unitA), atoms.summaries!!.units)
        assertEquals(setOf(a.path), atoms.fingerprints.keys)
        atoms.retainPaths(emptySet())
        assertNull(atoms.summaries)
        assertTrue(atoms.fingerprints.isEmpty())
    }

    @Test
    fun `interleaved shownFor calls keep reference stability per file list until save`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("lib/B.kt", "/repo/lib/B.kt", "fun b() {}\n")
        val unitA = unit(a, "fun a() {}")
        val unitB = unit(b, "fun b() {}")
        val summary = Summary(listOf(SummarySegment("Does it.")))
        val allFiles = listOf(a, b)
        val scoped = listOf(a)
        val atoms = ReviewAtoms()
        val store = AtomSummaries(listOf(unitA, unitB), mapOf(unitA.id to summary, unitB.id to summary))
        atoms.save(store, mapOf(a.path to a.fingerprint, b.path to b.fingerprint))

        val scopedFirst = atoms.shownFor(scoped)!!
        val allFirst = atoms.shownFor(allFiles)!!
        assertSame(scopedFirst, atoms.shownFor(scoped))
        assertSame(allFirst, atoms.shownFor(allFiles))

        val refreshedStore = AtomSummaries(listOf(unitA, unitB), mapOf(unitA.id to summary, unitB.id to summary))
        atoms.save(refreshedStore, mapOf(a.path to a.fingerprint, b.path to b.fingerprint))
        val scopedAfterSave = atoms.shownFor(scoped)!!
        assertNotSame(scopedFirst, scopedAfterSave)
        assertSame(scopedAfterSave, atoms.shownFor(scoped))
    }

    @Test
    fun `a scoped rerun does not inherit stale summaries for missing units inside the run`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() = 1\n")
        val b = CodeFile("src/B.kt", "/repo/src/B.kt", "fun b() = 2\n")
        val unitA = unit(a, "fun a() = 1", AtomKind.HUNK)
        val unitB = unit(b, "fun b() = 2", AtomKind.HUNK)
        val oldSummaryA = Summary(listOf(SummarySegment("Old A.")))
        val oldSummaryB = Summary(listOf(SummarySegment("Old B.")))
        val atoms = ReviewAtoms()
        atoms.save(
            AtomSummaries(listOf(unitA, unitB), mapOf(unitA.id to oldSummaryA, unitB.id to oldSummaryB)),
            mapOf(a.path to a.fingerprint, b.path to b.fingerprint),
        )

        val changedA = CodeFile(a.path, a.absolutePath, "fun a() = 99\n")
        val newUnitA = unit(a, "fun a() = 99", AtomKind.HUNK)
        atoms.merge(AtomSummaries(listOf(newUnitA), emptyMap()), mapOf(changedA.path to changedA.fingerprint))

        assertFalse(atoms.isCompleteFor(listOf(changedA)))
        val shownA = atoms.shownFor(listOf(changedA))!!
        assertNull(shownA.summary(newUnitA.id))
        assertEquals(listOf(newUnitA.id), shownA.missing().map { it.id })

        val shownAll = atoms.shownFor(listOf(changedA, b))!!
        assertNull(shownAll.summary(newUnitA.id))
        assertEquals(oldSummaryB, shownAll.summary(unitB.id))
    }

    @Test
    fun `a picked context names its atom scope`() {
        val directory = directoryScope("src/ui", listOf(CodeFile("src/ui/A.kt", "/repo/src/ui/A.kt", "x")))
        assertEquals(AtomScope("src/ui/", setOf("src/ui/A.kt"), "src/ui"), atomScopeOf(directory))
        assertTrue(atomScopeOf(directory).contains("src/ui/later/B.kt"))
        assertFalse(atomScopeOf(directory).contains("src/uix/B.kt"))
        val topic = directory.copy(kind = ContextScopeKind.CHANGE, label = "Rendering", path = null, files = listOf("a", "b"))
        assertEquals(AtomScope("Rendering", setOf("a", "b")), atomScopeOf(topic))
        val file = directory.copy(kind = ContextScopeKind.FILE, label = "File A.kt", path = "src/ui/A.kt")
        assertEquals("src/ui/A.kt", atomScopeOf(file).label)
    }

    @Test
    fun `snapshot coverage requires every current file to match its summarized fingerprint`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("src/B.kt", "/repo/src/B.kt", "fun b() {}\n")
        val c = CodeFile("src/C.kt", "/repo/src/C.kt", "fun c() {}\n")
        val unitA = unit(a, "fun a() {}")
        val unitB = unit(b, "fun b() {}")
        val summary = Summary(listOf(SummarySegment("Does it.")))
        val atoms = ReviewAtoms()
        assertFalse(atoms.isCompleteFor(listOf(a, b)))

        val store = AtomSummaries(listOf(unitA, unitB), mapOf(unitA.id to summary, unitB.id to summary))
        atoms.save(store, mapOf(a.path to a.fingerprint, b.path to b.fingerprint))
        assertTrue(atoms.isCompleteFor(listOf(a, b)))

        val editedB = CodeFile(b.path, b.absolutePath, "fun b() { changed() }\n")
        assertFalse(atoms.isCompleteFor(listOf(a, editedB)))

        assertFalse(atoms.isCompleteFor(listOf(a, b, c)))
    }
}
