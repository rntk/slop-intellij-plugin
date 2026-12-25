package dev.insight.review.wall

import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import dev.insight.review.WallScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class WallLoadingTest {
    private val paths = (1..6).map { "src/F$it.kt" }

    private fun block(
        path: String,
        loadMore: ((Int) -> WallBlock)? = null,
    ) = WallBlock(path, path, "", listOf(WallLine(WallLine.Kind.CONTEXT, " $path")), if (loadMore != null) 1 else 0, loadMore = loadMore)

    @Test
    fun listedPathsDropViewedFilesOnlyWhenFilteringToUnviewed() {
        val viewed = setOf("src/F2.kt")
        assertEquals(paths, wallListedPaths(paths, onlyUnviewed = false) { it in viewed })
        assertEquals(paths - viewed, wallListedPaths(paths, onlyUnviewed = true) { it in viewed })
    }

    @Test
    fun newScopeOrFirstContentLoadsTheFirstChunk() {
        val previous = linkedSetOf("src/F5.kt")
        assertEquals(paths.take(3).toSet(), wallLoadedPaths(paths, paths, previous, shownCount = 1, scopeChanged = true, chunk = 3))
        assertEquals(
            paths.take(3).toSet(),
            wallLoadedPaths(paths, emptyList(), emptySet(), shownCount = 0, scopeChanged = false, chunk = 3),
        )
    }

    @Test
    fun sameScopeKeepsLoadedPathsThatAreStillListed() {
        val loaded = linkedSetOf("src/F1.kt", "src/F4.kt", "src/F9.kt")
        val next = wallLoadedPaths(paths, paths + "src/F9.kt", loaded, shownCount = 3, scopeChanged = false, chunk = 3)
        assertEquals(listOf("src/F1.kt", "src/F4.kt"), next.toList())
    }

    @Test
    fun wallWithEveryFileLoadedLoadsNewFilesWhileTheyFitInAChunk() {
        val before = paths.take(2)
        val grown = paths.take(3)
        assertEquals(grown.toSet(), wallLoadedPaths(grown, before, before.toSet(), shownCount = 2, scopeChanged = false, chunk = 3))
        // Past a chunk the wall stops loading everything and keeps what it had.
        assertEquals(before.toSet(), wallLoadedPaths(paths, before, before.toSet(), shownCount = 2, scopeChanged = false, chunk = 3))
    }

    @Test
    fun wallWhoseLoadedFilesAllLeftStartsOverWithTheFirstChunk() {
        val next = wallLoadedPaths(paths.drop(2), paths.take(2), paths.take(2).toSet(), shownCount = 1, scopeChanged = false, chunk = 2)
        assertEquals(listOf("src/F3.kt", "src/F4.kt"), next.toList())
    }

    @Test
    fun shownBlocksFollowListedOrderAndSkipUnloadedOrMissingPaths() {
        val content =
            WallContent(WallScope(null, "t"), emptyList(), allPaths = paths, blockFor = { p ->
                if (p ==
                    "src/F3.kt"
                ) {
                    null
                } else {
                    block(p)
                }
            })
        val shown = wallShownBlocks(content, paths, setOf("src/F4.kt", "src/F1.kt", "src/F3.kt"), emptySet(), mutableMapOf())
        assertEquals(listOf("src/F1.kt", "src/F4.kt"), shown.map { it.path })
    }

    @Test
    fun expandedPathsShowAllTheirLinesAndReuseTheExpansionForAnUnchangedBlock() {
        var loads = 0
        val raw =
            block("src/F1.kt") {
                loads++
                block("src/F1.kt").copy(lines = List(3) { WallLine(WallLine.Kind.CONTEXT, " $it") })
            }
        val content = WallContent(WallScope(null, "t"), listOf(raw))
        val cache = mutableMapOf<String, Pair<WallBlock, WallBlock>>()
        val first = wallShownBlocks(content, listOf("src/F1.kt"), setOf("src/F1.kt"), setOf("src/F1.kt"), cache).single()
        val second = wallShownBlocks(content, listOf("src/F1.kt"), setOf("src/F1.kt"), setOf("src/F1.kt"), cache).single()
        assertEquals(3, first.lines.size)
        assertSame(first, second)
        assertEquals(1, loads)
        assertSame(raw, wallShownBlocks(content, listOf("src/F1.kt"), setOf("src/F1.kt"), emptySet(), cache).single())
    }
}
