package dev.insight.context.actions

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSymbol
import dev.insight.review.ui.LineSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextActionRulesTest {
    @Test
    fun codeWallRequiresSourceAndDoesNotOfferItself() {
        val source = facts(context(ContextScopeKind.FILE, lines = null))
        assertTrue(canOpenCodeWall(source))
        assertFalse(canOpenCodeWall(source.copy(origin = ContextOrigin.CODE_WALL)))
        assertFalse(canOpenCodeWall(source.copy(hasReviewFile = true)))
        assertFalse(canOpenCodeWall(source.copy(context = source.context.copy(side = SourceSide.BEFORE))))
        assertFalse(canOpenCodeWall(source.copy(context = source.context.copy(kind = ContextScopeKind.CHANGE))))
    }

    private fun context(
        kind: ContextScopeKind,
        side: SourceSide = SourceSide.CURRENT,
        lines: IntRange? = 3..5,
        symbol: String? = null,
        path: String? = "src/A.kt",
    ) = CodeContext(
        kind,
        kind.name,
        path,
        path?.let { "/p/$it" },
        lines,
        side,
        "text",
        symbol = symbol?.let { ContextSymbol("render", "A.render", it) },
    )

    private fun facts(
        context: CodeContext,
        origin: ContextOrigin = ContextOrigin.EDITOR,
        file: Boolean = true,
        review: Boolean = false,
        canvas: Boolean = false,
    ) = ContextFacts(context, origin, file, review, canvas)

    /** The ids of the actions available for [facts], in the order of the rules below. */
    private fun available(f: ContextFacts) =
        buildList {
            if (canOpenInEditor(f)) add("editor")
            if (canOpenInIdeDiff(f)) add("diff")
            if (canOpenOnCanvas(f)) add("canvas")
            if (canOpenDiffRelatedOnCanvas(f)) add("canvasRelated")
            if (canShowCallGraph(f)) add("graph")
            if (canOpenSideBySide(f)) add("chain")
            if (canShowInSummaryTree(f)) add("tree")
        }

    @Test
    fun sourceScopesOfAProjectFile() {
        val all = ContextScopeKind.entries
        val expected =
            mapOf(
                ContextScopeKind.SELECTION to listOf("editor", "canvas", "chain"),
                ContextScopeKind.LINE to listOf("editor", "canvas", "chain"),
                ContextScopeKind.HUNK to listOf("editor", "chain"),
                ContextScopeKind.FILE_DIFF to listOf("editor", "chain"),
                ContextScopeKind.CHANGE to emptyList(),
                ContextScopeKind.DIRECTORY to listOf("canvas"),
                ContextScopeKind.FILE to listOf("editor", "canvas", "chain", "tree"),
                ContextScopeKind.SUMMARY to emptyList(),
            )
        for (kind in all - ContextScopeKind.SYMBOL) {
            val lines = if (kind == ContextScopeKind.FILE) null else 3..5
            val expectedIds = expected.getValue(kind).filter { lines != null || it != "chain" }
            assertEquals(kind.name, expectedIds, available(facts(context(kind, lines = lines))))
        }
    }

    @Test
    fun symbolScopesByKind() {
        assertEquals(
            listOf("editor", "canvas", "graph", "chain"),
            available(facts(context(ContextScopeKind.SYMBOL, symbol = "function"))),
        )
        assertEquals(listOf("editor", "canvas", "chain"), available(facts(context(ContextScopeKind.SYMBOL, symbol = "class"))))
        assertEquals(listOf("editor", "canvas", "chain"), available(facts(context(ContextScopeKind.SYMBOL, symbol = "property"))))
        // A declaration of a language without call-graph support is not graph material.
        assertEquals(listOf("editor", "canvas", "chain"), available(facts(context(ContextScopeKind.SYMBOL, symbol = "symbol"))))
    }

    @Test
    fun theRemovedSideOfADiffIsNotOnDisk() {
        for (kind in ContextScopeKind.entries) {
            val f = facts(context(kind, SourceSide.BEFORE, symbol = "function"), ContextOrigin.DIFFS_WALL, review = true)
            val expectedCanvas = if (kind == ContextScopeKind.DIRECTORY) listOf("canvas") else emptyList()
            assertEquals(kind.name, expectedCanvas, available(f).filterNot { it == "diff" })
            val withCanvas = f.copy(hasCanvasCallback = true)
            assertEquals(
                kind.name,
                expectedCanvas,
                available(withCanvas).filterNot { it == "diff" || it == "canvasRelated" },
            )
        }
    }

    @Test
    fun anAfterSideBehavesLikeTheFileOnDisk() {
        val f = facts(context(ContextScopeKind.SYMBOL, SourceSide.AFTER, symbol = "function"), ContextOrigin.CODE_WALL)
        assertEquals(listOf("editor", "canvas", "graph", "chain"), available(f))
    }

    @Test
    fun reviewDiffScopesOfTheDiffsWall() {
        val wall = { kind: ContextScopeKind, canvas: Boolean ->
            available(facts(context(kind, SourceSide.AFTER, symbol = "function"), ContextOrigin.DIFFS_WALL, review = true, canvas = canvas))
        }
        assertEquals(listOf("editor", "diff", "canvas", "canvasRelated", "graph", "chain"), wall(ContextScopeKind.SYMBOL, true))
        // Opening only the file on canvas does not need the host's diff-graph callback; opening related diff files does.
        assertEquals(listOf("editor", "diff", "canvas", "graph", "chain"), wall(ContextScopeKind.SYMBOL, false))
        assertEquals(listOf("editor", "diff", "canvas", "canvasRelated", "chain"), wall(ContextScopeKind.HUNK, true))
        assertEquals(listOf("editor", "diff", "canvas", "canvasRelated", "chain"), wall(ContextScopeKind.FILE_DIFF, true))
        val file = context(ContextScopeKind.FILE, SourceSide.AFTER, lines = null)
        assertEquals(
            listOf("editor", "diff", "canvas", "canvasRelated", "tree"),
            available(facts(file, ContextOrigin.DIFFS_WALL, review = true, canvas = true)),
        )
        // The whole change has no single file to open.
        assertEquals(emptyList<String>(), wall(ContextScopeKind.CHANGE, true))
        assertEquals(listOf("canvas"), wall(ContextScopeKind.DIRECTORY, true))
    }

    @Test
    fun theIdeDiffDoesNotOfferItself() {
        val f = facts(context(ContextScopeKind.HUNK, SourceSide.AFTER), ContextOrigin.IDE_DIFF, review = true)
        assertEquals(listOf("editor", "canvas", "chain"), available(f))
    }

    @Test
    fun withoutAFileNothingOpens() {
        val f = facts(context(ContextScopeKind.SYMBOL, symbol = "function", path = null), file = false)
        assertEquals(emptyList<String>(), available(f))
    }

    @Test
    fun lineTraceFollowsTheContextSide() {
        val after = diffLineTrace("src/A.kt", context(ContextScopeKind.HUNK, SourceSide.AFTER, lines = 10..12))!!
        assertEquals(listOf(10, 11, 12), after.after)
        assertEquals(emptyList<Int>(), after.before)
        val before = diffLineTrace("src/A.kt", context(ContextScopeKind.SYMBOL, SourceSide.BEFORE, lines = 4..5))!!
        assertEquals(listOf(4, 5), before.before)
        assertEquals(LineSide.BEFORE, before.lines.first().side)
        assertNull(diffLineTrace("src/A.kt", context(ContextScopeKind.FILE_DIFF, lines = null)))
    }

    @Test
    fun chatInputGrowsBelowWhatIsTyped() {
        assertEquals("**ctx**", appendToChatInput("", "**ctx**"))
        assertEquals("**ctx**", appendToChatInput("  \n", "**ctx**"))
        assertEquals("why?\n\n**ctx**", appendToChatInput("why?\n", "**ctx**"))
    }

    @Test
    fun deepTopicsAvailableForDirectoryFileAndSymbolOnDisk() {
        assertTrue(canOpenDeepTopics(facts(context(ContextScopeKind.DIRECTORY, lines = null))))
        assertTrue(canOpenDeepTopics(facts(context(ContextScopeKind.FILE, lines = null))))
        assertTrue(canOpenDeepTopics(facts(context(ContextScopeKind.SYMBOL, lines = 10..25, symbol = "class"))))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.SYMBOL, lines = null, symbol = "class"))))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.LINE, lines = 10..10))))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.SELECTION, lines = 10..12))))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.CHANGE, lines = null, path = null), file = false)))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.FILE, SourceSide.BEFORE, lines = null), review = true)))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.DIRECTORY, lines = null), file = false)))
        assertTrue(canOpenDeepTopics(facts(context(ContextScopeKind.FILE_DIFF, SourceSide.AFTER, lines = null), review = true)))
        assertFalse(canOpenDeepTopics(facts(context(ContextScopeKind.FILE_DIFF, SourceSide.BEFORE, lines = null), review = true)))
        assertFalse(
            canOpenDeepTopics(facts(context(ContextScopeKind.FILE_DIFF, SourceSide.AFTER, lines = null), file = false, review = true)),
        )
        assertFalse(canOpenCodeTarget(facts(context(ContextScopeKind.FILE_DIFF, SourceSide.AFTER, lines = null), review = true)))
    }

    @Test
    fun scopedCodeViewsAllowDirectoryFileAndNonPatchMultiFileScopes() {
        val multiFile = context(ContextScopeKind.CHANGE, lines = null, path = null).copy(files = listOf("src/A.kt", "src/B.kt"))
        val patchChange = multiFile.copy(isPatch = true)
        val beforeChange = multiFile.copy(side = SourceSide.BEFORE)

        assertTrue(canOpenScopedCodeView(facts(context(ContextScopeKind.DIRECTORY, lines = null))))
        assertTrue(canOpenScopedCodeView(facts(context(ContextScopeKind.FILE, lines = null))))
        assertTrue(canOpenScopedCodeView(facts(multiFile, file = false)))
        assertTrue(canOpenDeepTopics(facts(multiFile, file = false)))

        assertFalse(canOpenCodeTarget(facts(multiFile, file = false)))
        assertFalse(canOpenScopedCodeView(facts(context(ContextScopeKind.SYMBOL, lines = 10..25, symbol = "class"))))
        assertFalse(canOpenScopedCodeView(facts(context(ContextScopeKind.LINE, lines = 10..10))))
        assertFalse(canOpenScopedCodeView(facts(context(ContextScopeKind.SUMMARY, lines = null))))
        assertFalse(canOpenScopedCodeView(facts(patchChange, file = false)))
        assertFalse(canOpenScopedCodeView(facts(beforeChange, file = false)))
        assertFalse(canOpenDeepTopics(facts(patchChange, file = false)))
    }
}
