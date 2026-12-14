package dev.insight.diff

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.diffScopes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MetricsContextPicksTest {
    private fun file(
        path: String,
        patch: String,
        after: String? = "x",
    ) = ReviewFile(path, "/$path", null, "modified", patch, path, "x", after)

    private val patch = "@@ -3,3 +3,3 @@\n keep\n-old retry here\n+new total here\n tail\n@@ -20,2 +20,3 @@\n keep\n+retry again\n"

    @Test fun testWordLocationIsTheFirstAddedLineOfAMostlyAddedWord() {
        val at = firstWordLocation(file("A.kt", patch), WordChange("retry", removed = 1, added = 1, paths = setOf("A.kt")))
        assertEquals(FileLocation(SourceSide.AFTER, 21), at)
    }

    @Test fun testWordLocationFallsBackToTheRemovedSide() {
        val at = firstWordLocation(file("A.kt", patch), WordChange("old", removed = 1, added = 0, paths = setOf("A.kt")))
        assertEquals(FileLocation(SourceSide.BEFORE, 4), at)
        val mostlyRemoved = firstWordLocation(file("A.kt", patch), WordChange("retry", removed = 3, added = 1, paths = setOf("A.kt")))
        assertEquals(FileLocation(SourceSide.BEFORE, 4), mostlyRemoved)
    }

    @Test fun testWordLocationNeedsAWholeToken() {
        assertNull(firstWordLocation(file("A.kt", patch), WordChange("ret", removed = 1, added = 1, paths = setOf("A.kt"))))
        assertNull(firstWordLocation(file("A.kt", patch), WordChange("keep", removed = 0, added = 1, paths = setOf("A.kt"))))
    }

    @Test fun testChangeScopeTakesTheGivenLabel() {
        val files = listOf(file("A.kt", patch), file("B.kt", patch))
        val scopes = diffScopes(files[0], 21, SourceSide.AFTER, emptyList(), files)
        val pick = ContextPick(ContextOrigin.OTHER, scopes, ContextData()).withChangeLabel("Files changing “retry”")
        val change = pick.candidates.single { it.kind == ContextScopeKind.CHANGE }
        assertEquals("Files changing “retry”", change.label)
        assertEquals(listOf("A.kt", "B.kt"), change.files)
        assertEquals(scopes.size, pick.candidates.size)
        assertEquals(scopes.filter { it.kind != ContextScopeKind.CHANGE }, pick.candidates.filter { it.kind != ContextScopeKind.CHANGE })
    }

    @Test fun testLargestBlockCarriesTheMostLines() {
        val small = MovedBlock("a", "b", 1..3, 1..3, 2)
        val large = MovedBlock("a", "b", 10..30, 5..25, 15)
        assertEquals(large, largestBlock(listOf(small, large)))
        assertNull(largestBlock(emptyList()))
    }

    @Test fun testPickerActionsActOnTheFileOfTheContext() {
        val a = file("A.kt", patch)
        val b = file("B.kt", patch)
        val opened = mutableListOf<Pair<List<String>, String>>()
        val session = ReviewDiffSession(listOf(a, b), { files, label -> opened += files.map { it.path } to label })
        val data = ContextData()
        addMetricsPickerActions(data, session, listOf(a, b))
        val wall = data[ContextKeys.OPEN_ON_DIFFS_WALL]!!

        fun context(
            kind: ContextScopeKind,
            path: String?,
            files: List<String>,
            label: String,
        ) = CodeContext(kind, label, path, null, null, SourceSide.AFTER, "", files = files)
        wall(context(ContextScopeKind.FILE_DIFF, "B.kt", listOf("B.kt"), "Diff of B.kt"))
        wall(context(ContextScopeKind.CHANGE, null, listOf("A.kt", "B.kt"), "Files changing x"))
        // A directory opens every file it lists, like a change.
        wall(context(ContextScopeKind.DIRECTORY, "src", listOf("A.kt", "B.kt"), "Directory src"))
        assertEquals(
            listOf(
                listOf("B.kt") to "Diff of B.kt",
                listOf("A.kt", "B.kt") to "Files changing x",
                listOf("A.kt", "B.kt") to "Directory src",
            ),
            opened,
        )
    }

    @Test fun testNoSessionAddsNoActions() {
        val data = ContextData()
        addMetricsPickerActions(data, null, listOf(file("A.kt", patch)))
        assertNull(data[ContextKeys.OPEN_ON_DIFFS_WALL])
    }
}
