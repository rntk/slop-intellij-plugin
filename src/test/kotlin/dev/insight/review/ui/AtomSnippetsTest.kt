package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import dev.insight.codereview.CodeFile
import dev.insight.context.ContextScopeKind
import dev.insight.context.directoryScope
import dev.insight.review.AtomScope
import dev.insight.review.AtomViewState
import dev.insight.review.IdentityMemo
import dev.insight.review.ReviewAtoms
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test

class AtomSnippetsTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun `windows pad cited rows, clamp them to the file and bounds, and merge overlaps`() {
        assertEquals(listOf(1..7), snippetWindows(listOf(3..5), 2, 100))
        assertEquals(listOf(8..12, 26..30), snippetWindows(listOf(28..29, 10..10), 2, 30))
        // Windows that would overlap or touch read as one.
        assertEquals(listOf(3..14), snippetWindows(listOf(5..6, 11..12), 2, 50))
        assertEquals(listOf(10..12), snippetWindows(listOf(10..11), 2, 50, bounds = 10..12))
        assertTrue(snippetWindows(listOf(3..5), 2, 0).isEmpty())
        assertTrue(snippetWindows(emptyList(), 2, 10).isEmpty())
        assertTrue(snippetWindows(listOf(40..41), 2, 30).isEmpty())
    }

    @Test
    fun `rows merge and digits follow the whole file`() {
        assertEquals(listOf(1..4, 9..9), mergeRows(listOf(9..9, 3..4, 1..2, 5..4)))
        assertEquals(3, lineDigits(120))
        assertEquals(1, lineDigits(0))
        val index = TextLineIndex("a\r\nb\n")
        assertEquals(listOf("a", "b"), (0 until index.lineCount).map(index::line))
        assertEquals("Diff rows 3–5, 9", rowsLabel(listOf(3..5, 9..9), AtomKind.HUNK))
        assertEquals("Lines 12–13", rowsLabel(listOf(12..13), AtomKind.DECLARATION))
    }

    private fun atom(
        id: String,
        rows: IntRange,
        kind: AtomKind = AtomKind.DECLARATION,
    ) = ReviewAtom(id, "src/A.kt", kind, id, rows, rows.joinToString("\n") { "line $it" })

    @Test
    fun `a sentence stands for its cited rows inside its unit, else the whole unit`() {
        val unit = AtomUnit.of(listOf(atom("a", 3..5), atom("b", 9..10)))
        val summary =
            Summary(
                listOf(
                    SummarySegment("Cites. ", listOf(SummarySource.Rows(4, 9))),
                    SummarySegment("Connects.", emptyList()),
                    SummarySegment(" Outside.", listOf(SummarySource.Rows(20, 22))),
                ),
            )
        val document = AtomDocument(AtomSummaries(listOf(unit), mapOf(unit.id to summary)))
        val cited = atomSentenceRows(document, unit, 0)
        assertEquals(listOf(4..5, 9..9), cited.rows)
        assertFalse(cited.wholeUnit)
        for (segment in listOf(1, 2, null)) {
            val whole = atomSentenceRows(document, unit, segment)
            assertEquals(listOf(3..5, 9..10), whole.rows)
            assertTrue(whole.wholeUnit)
        }
        val hunk = AtomUnit.of(listOf(atom("h", 7..12, AtomKind.HUNK)))
        assertEquals(7..12, atomSentenceRows(document, hunk, null).bounds)
    }

    @Test
    fun `a windowed patch shows its rows after the nearest hunk header and highlights cited rows`() {
        val patch = "diff header\n@@ -10,4 +10,4 @@ fun a\n a\n-b\n+c\n d\n e\n@@ -40,1 +40,1 @@\n-x\n+y\n"
        val view = PatchView(patch, 400, 1.0, window = 5..6, highlighted = setOf(5))
        assertEquals(listOf(2, 5, 6), view.shownRows())
        assertEquals(listOf(5), view.highlightedRows())
        // Line numbers count from the header, through rows that are parsed but not shown.
        assertEquals(listOf("hunk - - @@ -10,4 +10,4 @@ fun a", "added - 11 +c", "context 12 12  d"), view.describe())
        assertEquals(0, view.hiddenLines)
        val capped = PatchView(patch, 400, 1.0, window = 3..7, maxLines = 2)
        assertEquals(listOf(2, 3, 4), capped.shownRows())
        assertEquals(3, capped.hiddenLines)
        // A window starting at a header shows no second header.
        assertEquals(listOf(8, 9, 10), PatchView(patch, 400, 1.0, window = 8..10).shownRows())
        // The default stays the whole patch from its first row.
        assertEquals((1..10).toList(), PatchView(patch, 400, 1.0).shownRows())
    }

    @Test
    fun `summaries show only for files unchanged since they were written`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("src/B.kt", "/repo/src/B.kt", "fun b() {}\n")
        val unitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#a", a.path, AtomKind.FILE, "A", 1..1, "fun a() {}")))
        val unitB = AtomUnit.of(listOf(ReviewAtom("src/B.kt#b", b.path, AtomKind.FILE, "B", 1..1, "fun b() {}")))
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
        val unitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#a", a.path, AtomKind.FILE, "A", 1..1, "fun a() {}")))
        val unitB = AtomUnit.of(listOf(ReviewAtom("lib/B.kt#b", b.path, AtomKind.FILE, "B", 1..1, "fun b() {}")))
        val summary = Summary(listOf(SummarySegment("Does it.")))
        val atoms = ReviewAtoms()
        val view = AtomViewState<CodeFile>()
        val files = listOf(a, b)
        assertSame(files, view.filesIn(files))

        view.scope = AtomScope("src/", emptySet(), "src")
        val scoped = view.filesIn(files)
        assertEquals(listOf(a), scoped)
        assertSame(scoped, view.filesIn(files))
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
        val unitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#a", a.path, AtomKind.FILE, "A", 1..1, "fun a() {}")))
        val unitB = AtomUnit.of(listOf(ReviewAtom("src/B.kt#b", b.path, AtomKind.FILE, "B", 1..1, "fun b() {}")))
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
        val unitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#a", a.path, AtomKind.FILE, "A", 1..1, "fun a() {}")))
        val unitB = AtomUnit.of(listOf(ReviewAtom("lib/B.kt#b", b.path, AtomKind.FILE, "B", 1..1, "fun b() {}")))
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
        val unitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#h1", a.path, AtomKind.HUNK, "H1", 1..1, "fun a() = 1")))
        val unitB = AtomUnit.of(listOf(ReviewAtom("src/B.kt#h1", b.path, AtomKind.HUNK, "H1", 1..1, "fun b() = 2")))
        val oldSummaryA = Summary(listOf(SummarySegment("Old A.")))
        val oldSummaryB = Summary(listOf(SummarySegment("Old B.")))
        val atoms = ReviewAtoms()
        atoms.save(
            AtomSummaries(listOf(unitA, unitB), mapOf(unitA.id to oldSummaryA, unitB.id to oldSummaryB)),
            mapOf(a.path to a.fingerprint, b.path to b.fingerprint),
        )

        val changedA = CodeFile(a.path, a.absolutePath, "fun a() = 99\n")
        val newUnitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#h1", a.path, AtomKind.HUNK, "H1", 1..1, "fun a() = 99")))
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
    fun `status reads the run's state and the button what it would do`() {
        val unit = AtomUnit.of(listOf(atom("a", 1..2)))
        val none = AtomsContent(emptyList(), null, dev.insight.review.ReviewTopics(emptyList()))
        assertEquals("Generate", AtomsHeader.buttonText(none))
        assertEquals("Atoms (experimental) · 0 files · not summarized yet", AtomsHeader.statusText(none))
        val partial = none.copy(summaries = AtomSummaries(listOf(unit)), progress = "Summarizing — 0 of 1 units")
        assertEquals("Continue", AtomsHeader.buttonText(partial))
        assertEquals(
            "Atoms (experimental) · 0 files · 0 of 1 unit summarized · Summarizing — 0 of 1 units",
            AtomsHeader.statusText(partial),
        )
        assertEquals("Stop", AtomsHeader.buttonText(partial.copy(running = true)))
        val done = none.copy(summaries = AtomSummaries(listOf(unit), mapOf(unit.id to Summary(listOf(SummarySegment("x"))))))
        assertEquals("Regenerate", AtomsHeader.buttonText(done))
        // Even when the filtered store is complete, new or edited files keep the button on Continue.
        val uncovered = done.copy(allFilesCovered = false)
        assertEquals("Continue", AtomsHeader.buttonText(uncovered))
    }

    @Test
    fun `snapshot coverage requires every current file to match its summarized fingerprint`() {
        val a = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() {}\n")
        val b = CodeFile("src/B.kt", "/repo/src/B.kt", "fun b() {}\n")
        val c = CodeFile("src/C.kt", "/repo/src/C.kt", "fun c() {}\n")
        val unitA = AtomUnit.of(listOf(ReviewAtom("src/A.kt#a", a.path, AtomKind.FILE, "A", 1..1, "fun a() {}")))
        val unitB = AtomUnit.of(listOf(ReviewAtom("src/B.kt#b", b.path, AtomKind.FILE, "B", 1..1, "fun b() {}")))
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

    @Test
    fun `identity memo keeps reference stability until inputs change or clear is called`() {
        var calls = 0
        val identityMemo = IdentityMemo<AtomScope, List<String>, List<String>>()
        val scope1 = AtomScope("s", setOf("a"))
        val scopeEqual = AtomScope("s", setOf("a"))
        val list1 = listOf("a")

        fun copyFirst(list: List<String>): List<String> {
            calls++
            return list.toList()
        }

        val first = identityMemo.get(scope1, list1) { _, l -> copyFirst(l) }
        assertSame(first, identityMemo.get(scope1, list1) { _, l -> copyFirst(l) })
        assertEquals(1, calls)

        // firstByIdentity = true treats a new equal instance as a miss.
        identityMemo.get(scopeEqual, list1) { _, l -> copyFirst(l) }
        assertEquals(2, calls)
        identityMemo.clear()
        identityMemo.get(scopeEqual, list1) { _, l -> copyFirst(l) }
        assertEquals(3, calls)

        // firstByIdentity = false matches equal first inputs while keeping list identity.
        var eqCalls = 0
        val eqMemo = IdentityMemo<AtomScope, List<String>, List<String>>(firstByIdentity = false)

        fun copyEq(list: List<String>): List<String> {
            eqCalls++
            return list.toList()
        }
        val eqFirst = eqMemo.get(scope1, list1) { _, l -> copyEq(l) }
        assertSame(eqFirst, eqMemo.get(scopeEqual, list1) { _, l -> copyEq(l) })
        assertEquals(1, eqCalls)
        eqMemo.get(scopeEqual, listOf("a")) { _, l -> copyEq(l) }
        assertEquals(2, eqCalls)
    }

    @Test
    fun `line and patch indexes match unindexed slicing and PatchView windows`() {
        val textIndex = TextLineIndex("first\r\nsecond\nthird\n")
        assertEquals(3, textIndex.lineCount)
        assertEquals("second\nthird", textIndex.slice(2..3))
        assertEquals(0, TextLineIndex("").lineCount)

        val patch = "diff header\n@@ -10,4 +10,4 @@ fun a\n a\n-b\n+c\n d\n e\n@@ -40,1 +40,1 @@\n-x\n+y\n"
        val patchIndex = PatchLineIndex(patch)
        assertEquals(10, patchIndex.lineCount)
        assertEquals(2, patchIndex.addedLines)
        assertEquals(2, patchIndex.removedLines)
        for (window in listOf(null, 1..3, 5..6, 8..10, 9..10)) {
            val plain = PatchView(patch, 400, 1.0, window = window, highlighted = setOf(5, 9))
            val indexed = PatchView(patch, 400, 1.0, window = window, highlighted = setOf(5, 9), index = patchIndex)
            assertEquals(plain.shownRows(), indexed.shownRows())
            assertEquals(plain.highlightedRows(), indexed.highlightedRows())
            assertEquals(plain.describe(), indexed.describe())
            assertEquals(plain.hiddenLines, indexed.hiddenLines)
        }
        val plainCapped = PatchView(patch, 400, 1.0, window = 3..7, maxLines = 2)
        val indexedCapped = PatchView(patch, 400, 1.0, window = 3..7, maxLines = 2, index = patchIndex)
        assertEquals(plainCapped.shownRows(), indexedCapped.shownRows())
        assertEquals(plainCapped.hiddenLines, indexedCapped.hiddenLines)
    }
}
