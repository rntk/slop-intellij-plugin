package dev.insight.context

import dev.insight.agent.SourceSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ContextPickerModelTest {
    private fun context(
        kind: ContextScopeKind,
        lines: IntRange?,
        text: String,
        path: String? = "src/a/B.kt",
        patch: Boolean = false,
        files: List<String> = listOfNotNull(path),
    ) = CodeContext(kind, "label", path, null, lines, SourceSide.CURRENT, text, patch, files = files)

    @Test
    fun scopeGroupsSeparatePatchesFromFileSetsAndKeepSummaryOrder() {
        val files = context(ContextScopeKind.CHANGE, null, "")
        val summary = context(ContextScopeKind.SUMMARY, null, "")
        assertEquals(
            listOf(
                PickerRow.Header("CHANGES"),
                PickerRow.Scope(2),
                PickerRow.Header("FILES"),
                PickerRow.Scope(0),
                PickerRow.Header("SUMMARIES"),
                PickerRow.Scope(1),
                PickerRow.Scope(3),
            ),
            scopeRows(listOf(files, summary, files.copy(isPatch = true), summary)) { it.name },
        )
        assertEquals(listOf(PickerRow.Scope(0)), scopeRows(listOf(files)) { it.name })
    }

    @Test
    fun detailDoesNotRepeatTheLabel() {
        val line = context(ContextScopeKind.LINE, 42..42, "").copy(label = "Line 42")
        assertEquals("", scopeDetail(line, Int::toString, Int::toString))
    }

    @Test
    fun noActionsLeavesTheMutedNote() {
        assertEquals(listOf(PickerRow.Empty), actionRows(emptyList()))
    }

    @Test
    fun knownGroupsComeFirstThenOthersAlphabetically() {
        val actions =
            listOf(
                StubContextAction("copy", "Copy"),
                StubContextAction("zeta", "Zeta"),
                StubContextAction("chat", "Ask"),
                StubContextAction("beta", "Beta"),
                StubContextAction("graph", "Explore"),
                StubContextAction("diff", "Open", order = 2),
                StubContextAction("editor", "Open", order = 1),
                StubContextAction("canvas", "Open", title = "Canvas", order = 2),
            )
        val arranged = arrangeActions(actions)
        assertEquals(listOf("Open", "Explore", "Ask", "Copy", "Beta", "Zeta"), arranged.map { it.first })
        assertEquals(listOf("editor", "canvas", "diff"), arranged.first().second.map { it.id })
    }

    @Test
    fun rowsListEachHeaderBeforeItsActions() {
        val a = StubContextAction("a", "Open")
        val b = StubContextAction("b", "Open")
        val c = StubContextAction("c", "Copy")
        assertEquals(
            listOf(PickerRow.Header("Open"), PickerRow.Item(a), PickerRow.Item(b), PickerRow.Header("Copy"), PickerRow.Item(c)),
            actionRows(arrangeActions(listOf(c, b, a))),
        )
    }

    @Test
    fun blankFilterKeepsEveryActionAndSelectsNothing() {
        val a = StubContextAction("Open in editor", "Open")
        val matches = filterActions(listOf(a), "  ")
        assertEquals(actionRows(arrangeActions(listOf(a))), matches.rows)
        assertNull(matches.best)
    }

    @Test
    fun filterMatchesWordStartsAndCaseAndKeepsTheSections() {
        val editor = StubContextAction("Open in editor", "Open")
        val diff = StubContextAction("Open IDE diff", "Open")
        val graph = StubContextAction("Call graph", "Explore")
        val path = StubContextAction("Copy path", "Copy")
        val matches = filterActions(listOf(editor, diff, graph, path), "op dif")
        assertEquals(listOf(PickerRow.Header("Open"), PickerRow.Item(diff)), matches.rows)
        assertSame(diff, matches.best)
        assertEquals(listOf(PickerRow.Header("Explore"), PickerRow.Item(graph)), filterActions(listOf(editor, graph, path), "GRAPH").rows)
    }

    @Test
    fun aTitleMatchBeatsAGroupMatch() {
        val copyOpen = StubContextAction("Copy open files", "Copy")
        val editor = StubContextAction("Editor", "Open")
        val matches = filterActions(listOf(editor, copyOpen), "open")
        assertEquals(
            listOf(PickerRow.Header("Open"), PickerRow.Item(editor), PickerRow.Header("Copy"), PickerRow.Item(copyOpen)),
            matches.rows,
        )
        assertSame("Only the title of the copy action names it", copyOpen, matches.best)
    }

    @Test
    fun aFilterWithoutMatchesLeavesItsOwnNote() {
        assertEquals(listOf(PickerRow.NoMatch), filterActions(listOf(StubContextAction("Copy path", "Copy")), "zzz").rows)
        assertEquals(listOf(PickerRow.Empty), filterActions(emptyList(), "zzz").rows)
    }

    @Test
    fun detailNamesTheLinesOrTheSize() {
        val lines = { n: Int -> "$n lines" }
        val files = { n: Int -> "$n files" }
        assertEquals("42", scopeDetail(context(ContextScopeKind.LINE, 42..42, "x"), lines, files))
        assertEquals("10-20", scopeDetail(context(ContextScopeKind.SYMBOL, 10..20, "x"), lines, files))
        assertEquals("3 lines", scopeDetail(context(ContextScopeKind.FILE, null, "a\nb\nc\n"), lines, files))
        assertEquals("2 files", scopeDetail(context(ContextScopeKind.CHANGE, null, "x", null, true, listOf("a", "b")), lines, files))
        assertEquals("", scopeDetail(context(ContextScopeKind.SUMMARY, null, "Summary prose"), lines, files))
        assertEquals(
            "2 files",
            scopeDetail(context(ContextScopeKind.SUMMARY, null, "Change prose", path = null, files = listOf("a", "b")), lines, files),
        )
    }

    @Test
    fun fileSetsPreviewTheirPathsInsteadOfTheirContents() {
        val paths = listOf("src/a/B.kt", "src/a/C.kt")
        val change = context(ContextScopeKind.CHANGE, null, "class B", path = null, files = paths)
        assertEquals("src/a/B.kt\nsrc/a/C.kt", previewText(change))
        assertEquals("src/a/B.kt\nsrc/a/C.kt", previewText(change.copy(isPatch = true)))
        assertEquals("context.txt", previewFileName(change.copy(isPatch = true)))
        val directory = context(ContextScopeKind.DIRECTORY, null, "class B", path = "src/a", files = paths.take(1))
        assertEquals("src/a/B.kt", previewText(directory))
        assertEquals("An unlisted directory's text is its listing", "B.kt", previewText(directory.copy(text = "B.kt", files = emptyList())))
        assertEquals("One file keeps its content", "class B", previewText(change.copy(files = paths.take(1))))
        assertEquals("A.kt:3", previewText(change.copy(preview = "A.kt:3")))
    }

    @Test
    fun previewFollowsThePathOrThePatch() {
        assertEquals("B.kt", previewFileName(context(ContextScopeKind.FILE, null, "")))
        assertEquals("context.diff", previewFileName(context(ContextScopeKind.HUNK, 1..2, "", patch = true)))
        assertEquals("context.txt", previewFileName(context(ContextScopeKind.CHANGE, null, "", path = null)))
        assertEquals(10, previewFirstLine(context(ContextScopeKind.SYMBOL, 10..12, "")))
        assertEquals(null, previewFirstLine(context(ContextScopeKind.HUNK, 10..12, "", patch = true)))
    }
}
