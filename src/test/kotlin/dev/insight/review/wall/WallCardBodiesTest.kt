package dev.insight.review.wall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallCardBodiesTest {
    private val bodies = WallCardBodies()

    @Test
    fun aPackCapsTallCardsAndKeepsTheirScrollInside() {
        bodies.fit("a", contentHeight = 500, cap = 200)
        bodies.fit("b", contentHeight = 150, cap = 200)
        assertEquals(mapOf("a" to 200), bodies.compact)

        bodies.scrolls["a"] = 300
        bodies.fit("a", contentHeight = 500, cap = 400)
        assertEquals(100, bodies.scrolls["a"])
        bodies.fit("a", contentHeight = 500, cap = 500)
        assertTrue(bodies.compact.isEmpty() && bodies.scrolls.isEmpty())
    }

    @Test
    fun aCardTheReaderExpandedStaysWhole() {
        assertFalse(bodies.expand("a"))
        assertFalse(bodies.isExpanded("a"))
        bodies.fit("a", contentHeight = 500, cap = 200)
        assertTrue(bodies.expand("a"))
        bodies.fit("a", contentHeight = 500, cap = 200)
        bodies.capJoined("a", contentHeight = 500, cap = 200)
        assertTrue(bodies.compact.isEmpty())

        bodies.scrolls["a"] = 40
        bodies.compact("a", 200)
        assertEquals(200, bodies.compact["a"])
        assertNull(bodies.scrolls["a"])
        assertFalse(bodies.isExpanded("a"))
    }

    @Test
    fun aJoiningCardKeepsTheCapItHas() {
        bodies.capJoined("a", contentHeight = 500, cap = 200)
        bodies.capJoined("a", contentHeight = 500, cap = 300)
        bodies.capJoined("b", contentHeight = 200, cap = 200)
        assertEquals(mapOf("a" to 200), bodies.compact)
    }

    @Test
    fun foldingAllUnfoldsOnlyWhenEveryCardIsFolded() {
        val paths = listOf("a", "b")
        bodies.toggleFold("a")
        bodies.toggleFoldAll(paths)
        assertEquals(setOf("a", "b"), bodies.folded)
        bodies.toggleFoldAll(paths)
        assertTrue(bodies.folded.isEmpty())

        bodies.toggleFold("a")
        assertTrue(bodies.unfold("a"))
        assertFalse(bodies.unfold("a"))
    }

    @Test
    fun revealingScrollsToTheLeftEdge() {
        bodies.horizontalScrolls["a"] = 30
        bodies.reveal("a", 70)
        assertEquals(70, bodies.scrolls["a"])
        assertNull(bodies.horizontalScrolls["a"])
    }

    @Test
    fun cardsThatLeaveAreForgotten() {
        for (path in listOf("a", "b")) {
            bodies.fit(path, contentHeight = 500, cap = 200)
            bodies.toggleFold(path)
            bodies.scrolls[path] = 1
            bodies.horizontalScrolls[path] = 1
        }
        bodies.retain(setOf("b"))
        for (kept in listOf(bodies.compact.keys, bodies.folded, bodies.scrolls.keys, bodies.horizontalScrolls.keys)) {
            assertEquals(setOf("b"), kept)
        }
        bodies.clear()
        assertTrue(bodies.compact.isEmpty() && bodies.folded.isEmpty() && bodies.scrolls.isEmpty() && bodies.horizontalScrolls.isEmpty())
    }
}
