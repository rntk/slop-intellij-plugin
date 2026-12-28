package dev.insight.review.wall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WallLinkHighlightTest {
    /** The ticks of the timers that run now. */
    private val running = mutableListOf<() -> Unit>()
    private val expired = mutableListOf<String>()
    private val highlight =
        WallLinkHighlight({ _, _, tick ->
            running += tick
            { running -= tick }
        }) { expired += it }

    @Test
    fun rowsAreEmphasizedUntilTheirTimeIsUp() {
        highlight.show("a", setOf(1, 2))
        assertEquals(setOf(1, 2), highlight.rows("a"))
        assertEquals(emptySet<Int>(), highlight.rows("b"))
        running.single()()
        assertEquals(emptySet<Int>(), highlight.rows("a"))
        assertEquals(listOf("a"), expired)
    }

    @Test
    fun anotherTargetRestartsTheTimeAndOneWithoutRowsEndsIt() {
        highlight.show("a", setOf(1))
        highlight.show("b", setOf(3))
        assertEquals("b", highlight.path)
        assertEquals(1, running.size)
        highlight.show("c", emptySet())
        assertNull(highlight.path)
        assertEquals(0, running.size)
        assertEquals(emptyList<String>(), expired)
    }
}
