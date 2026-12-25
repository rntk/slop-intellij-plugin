package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.context.ContextScopeKind
import dev.insight.core.readSynchronously
import dev.insight.model.ReviewFile
import dev.insight.review.WordScope

/** The picker's scopes for what the metric charts point at: words, chart scopes and moved blocks. */
class MetricsContextPickPlatformTest : BasePlatformTestCase() {
    private fun file(
        path: String,
        patch: String,
    ) = ReviewFile(path, "/project/$path", null, "modified", patch, path, "x", "x")

    private val a = file("src/A.kt", "@@ -3,1 +3,1 @@\n-old\n+retry\n")
    private val b = file("src/B.kt", "@@ -8,1 +8,1 @@\n-before\n+retry again\n")

    fun testAWordPicksItsFirstChangedLineAndNamesTheChangeAfterIt() {
        val word = WordChange("retry", removed = 0, added = 2, paths = setOf(a.path, b.path))
        val pick = readSynchronously { wordContextPick(project, word, listOf(a, b), null) }!!

        val change = pick.candidates.single { it.kind == ContextScopeKind.CHANGE }
        assertEquals("Files changing “retry”", change.label)
        assertEquals(listOf(a.path, b.path), change.files)
        assertEquals(3..3, pick.candidates.single { it.kind == ContextScopeKind.LINE }.lines)
        assertNull(readSynchronously { wordContextPick(project, word, emptyList(), null) })
    }

    fun testAChartScopePicksADirectoryOneFileOrTheWholeChange() {
        fun pick(
            scope: WordScope,
            files: List<ReviewFile>,
        ) = readSynchronously { scopeContextPick(project, scope, files, null) }

        assertNull(pick(WordScope("", directory = true, files = 0), emptyList()))
        assertEquals(
            listOf(ContextScopeKind.DIRECTORY),
            pick(WordScope("src", directory = true, files = 1), listOf(a))!!.candidates.map {
                it.kind
            },
        )
        assertEquals(
            listOf(ContextScopeKind.CHANGE),
            pick(WordScope("", directory = true, files = 2), listOf(a, b))!!.candidates.map { it.kind },
        )
        val one = pick(WordScope(a.path, directory = false, files = 1), listOf(a))!!
        assertTrue(one.candidates.any { it.kind == ContextScopeKind.FILE_DIFF && it.path == a.path })
    }

    fun testAMovedBlockOffersTheLinesItArrivedAtAndTheLinesItLeft() {
        val block = MovedBlock(a.path, b.path, 3..3, 8..8, 1)
        val pick = readSynchronously { movePick(project, a, b, block, null) }!!

        val lines = pick.candidates.filter { it.path == b.path || it.path == a.path }
        assertTrue(lines.any { it.path == b.path && it.side == SourceSide.AFTER && it.lines == 8..8 })
        assertTrue(lines.any { it.path == a.path && it.side == SourceSide.BEFORE && it.lines == 3..3 })
        assertEquals(1, pick.candidates.count { it.kind == ContextScopeKind.CHANGE })

        val alone = readSynchronously { movePick(project, a, null, null, null) }!!
        assertTrue(alone.candidates.all { it.path == a.path })
    }
}
