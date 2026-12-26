package dev.insight.review.wall

import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import dev.insight.review.WallScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallContentStateTest {
    private val viewed = mutableSetOf<String>()
    private val state = WallContentState(chunk = 2)

    private fun block(path: String) = WallBlock(path, path, "", listOf(WallLine(WallLine.Kind.CONTEXT, " $path")), 0)

    private fun content(
        vararg paths: String,
        title: String = "All",
        block: (String) -> WallBlock = ::block,
    ) = WallContent(WallScope(null, title), paths.map(block))

    /** Receives [content] and shows its blocks at once, as a wall that does not animate. */
    private fun show(
        content: WallContent,
        onlyUnviewed: Boolean = false,
    ): WallContentUpdate {
        val update = state.receive(content, onlyUnviewed) { it in viewed }
        val blocks = state.blocks(update)
        state.list(update, blocks.size)
        state.show(blocks)
        return update
    }

    private fun shown() = state.shown.map { it.path }

    @Test
    fun aNewScopeStartsWithItsFirstChunkAndTheSameOneKeepsWhatWasLoaded() {
        val first = show(content("a", "b", "c", "d"))
        assertTrue(first.scopeChanged && first.wasEmpty)
        assertEquals(listOf("a", "b"), shown())
        assertEquals(2, state.remainingCount)

        assertEquals(1, state.loadNext(1))
        val same = show(content("a", "b", "c", "d"))
        assertFalse(same.scopeChanged || same.wasEmpty)
        assertEquals(listOf("a", "b", "c"), shown())

        assertTrue(show(content("d", "c", "b", "a", title = "Other")).scopeChanged)
        assertEquals(listOf("d", "c"), shown())
    }

    @Test
    fun loadingStopsAtTheLastFile() {
        show(content("a", "b", "c"))
        assertTrue(state.load("c"))
        assertFalse(state.load("c"))
        assertEquals(0, state.loadNext(5))
        show(content("a", "b", "c"))
        assertEquals(0, state.remainingCount)
    }

    @Test
    fun aFilteredOutFileReturnsLoaded() {
        val files = content("a", "b", "c", "d")
        show(files)
        viewed += "a"
        val update = show(files, onlyUnviewed = true)
        assertEquals(listOf("b", "c", "d"), update.listed)
        assertEquals(listOf("a", "b", "c", "d"), update.previouslyListed)
        assertEquals(listOf("b"), shown())
        assertEquals(setOf("a"), state.hiddenLoadedPaths)

        viewed.clear()
        show(files, onlyUnviewed = true)
        assertEquals(listOf("a", "b"), shown())
        assertEquals(emptySet<String>(), state.hiddenLoadedPaths)
    }

    @Test
    fun hiddenFilesAreForgottenWithTheirContentOrScope() {
        show(content("a", "b", "c"))
        viewed += "a"
        show(content("a", "b", "c"), onlyUnviewed = true)
        show(content("b", "c"), onlyUnviewed = true)
        assertEquals(emptySet<String>(), state.hiddenLoadedPaths)

        viewed += "b"
        show(content("b", "c"), onlyUnviewed = true)
        assertEquals(setOf("b"), state.hiddenLoadedPaths)
        show(content("b", "c", title = "Other"), onlyUnviewed = true)
        assertEquals(emptySet<String>(), state.hiddenLoadedPaths)
    }

    @Test
    fun refillLoadsUpToAChunkAgain() {
        val files = content("a", "b", "c")
        viewed += listOf("a", "b")
        show(files, onlyUnviewed = true)
        assertEquals(listOf("c"), shown())
        state.refill()
        show(files)
        assertEquals(listOf("a", "c"), shown())
        state.refill()
        assertFalse(state.isLoaded("b"))
    }

    @Test
    fun cutLinesLoadOnceAndLastWithTheScope() {
        var loads = 0
        val long = { path: String ->
            block(path).copy(hiddenLines = 1, loadMore = {
                loads++
                block(path).copy(title = "whole $path")
            })
        }
        show(content("a", block = long))
        assertFalse(state.expandLines("missing"))
        assertTrue(state.expandLines("a"))
        show(content("a", block = long))
        show(content("a", block = long))
        assertEquals("whole a", state.shown.single().title)
        assertEquals(1, loads)
        assertFalse("Nothing is left to load", state.expandLines("a"))

        show(content("a", title = "Other", block = long))
        assertEquals("a", state.shown.single().title)
    }
}
